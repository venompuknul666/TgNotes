package com.example.tgnote

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

sealed interface SendResult {
    data object Success : SendResult

    /**
     * @param attachmentsSent true, если изображения уже доставлены, а ошибка случилась на
     * последующем шаге (отправка длинного текста). Повторять отправку вложений не нужно.
     */
    data class Error(val message: String, val attachmentsSent: Boolean = false) : SendResult
}

object TelegramClient {
    const val MAX_TEXT_LENGTH = 4096
    const val MAX_CAPTION_LENGTH = 1024
    const val MAX_IMAGES = 10

    private const val MAX_PHOTO_BYTES = 10 * 1024 * 1024        // лимит Telegram для sendPhoto
    private const val MAX_TOTAL_BYTES = 45L * 1024 * 1024       // запас до лимита запроса в 50 МБ
    private val CRLF = "\r\n".toByteArray(Charsets.UTF_8)

    private class AttachmentException(message: String) : Exception(message)
    private class Prepared(val bytes: ByteArray, val mime: String, val ext: String)

    // ───────────────────────── публичное API ─────────────────────────

    /** Только текст. Сигнатура сохранена для MainActivity. */
    suspend fun sendMessage(token: String, chatId: String, text: String): SendResult =
        withContext(Dispatchers.IO) { postText(token, chatId, text.trim()) }

    /**
     * Текст и/или изображения:
     *  - 0 изображений: sendMessage
     *  - 1 изображение: sendPhoto
     *  - 2–10 изображений: sendMediaGroup
     * Если текст длиннее 1024 символов (лимит подписи), он уходит отдельным сообщением после фото.
     */
    suspend fun send(
        context: Context,
        token: String,
        chatId: String,
        text: String,
        images: List<Uri>
    ): SendResult = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        if (images.isEmpty()) return@withContext postText(token, chatId, trimmed)

        if (trimmed.length > MAX_TEXT_LENGTH) {
            return@withContext SendResult.Error(
                "Слишком длинное сообщение: ${trimmed.length} из $MAX_TEXT_LENGTH символов"
            )
        }
        if (images.size > MAX_IMAGES) {
            return@withContext SendResult.Error("Можно отправить не более $MAX_IMAGES изображений")
        }

        val prepared = try {
            prepareAll(context.contentResolver, images)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext SendResult.Error(
                e.message ?: "Не удалось подготовить изображения"
            )
        }

        val captionFits = trimmed.length <= MAX_CAPTION_LENGTH
        val caption = trimmed.takeIf { it.isNotEmpty() && captionFits }

        val mediaResult = if (prepared.size == 1) {
            postPhoto(token, chatId, caption, prepared[0])
        } else {
            postMediaGroup(token, chatId, caption, prepared)
        }
        if (mediaResult is SendResult.Error) return@withContext mediaResult

        if (trimmed.isNotEmpty() && !captionFits) {
            val textResult = postText(token, chatId, trimmed)
            if (textResult is SendResult.Error) {
                return@withContext SendResult.Error(
                    "Фото отправлены, но текст не доставлен: ${textResult.message}",
                    attachmentsSent = true
                )
            }
        }
        SendResult.Success
    }

    // ───────────────────────── методы Bot API ─────────────────────────

    private fun postText(token: String, chatId: String, text: String): SendResult {
        if (text.isBlank()) return SendResult.Error("Нечего отправлять")
        if (text.length > MAX_TEXT_LENGTH) {
            return SendResult.Error("Слишком длинное сообщение: ${text.length} из $MAX_TEXT_LENGTH символов")
        }
        val body = JSONObject()
            .put("chat_id", chatId.trim())
            .put("text", text)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return request(token, "sendMessage", "application/json; charset=utf-8", body.size.toLong()) {
            it.write(body)
        }
    }

    private fun postPhoto(token: String, chatId: String, caption: String?, photo: Prepared): SendResult {
        val mp = Multipart().apply {
            field("chat_id", chatId.trim())
            if (caption != null) field("caption", caption)
            file("photo", "photo.${photo.ext}", photo.mime, photo.bytes)
        }
        return request(token, "sendPhoto", mp.contentType, mp.length()) { mp.writeTo(it) }
    }

    private fun postMediaGroup(
        token: String,
        chatId: String,
        caption: String?,
        photos: List<Prepared>
    ): SendResult {
        val media = JSONArray()
        photos.forEachIndexed { i, _ ->
            val item = JSONObject()
                .put("type", "photo")
                .put("media", "attach://photo_$i")
            if (i == 0 && caption != null) item.put("caption", caption)
            media.put(item)
        }
        val mp = Multipart().apply {
            field("chat_id", chatId.trim())
            field("media", media.toString())
            photos.forEachIndexed { i, p -> file("photo_$i", "photo_$i.${p.ext}", p.mime, p.bytes) }
        }
        return request(token, "sendMediaGroup", mp.contentType, mp.length()) { mp.writeTo(it) }
    }

    // ───────────────────────── HTTP ─────────────────────────

    private fun request(
        token: String,
        method: String,
        contentType: String,
        contentLength: Long,
        write: (OutputStream) -> Unit
    ): SendResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://api.telegram.org/bot${token.trim()}/$method")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Content-Type", contentType)
                setFixedLengthStreamingMode(contentLength)
            }
            conn.outputStream.use(write)

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

            val payload = runCatching { JSONObject(response) }.getOrNull()
            if (code in 200..299 && payload?.optBoolean("ok", false) == true) {
                SendResult.Success
            } else {
                SendResult.Error(mapError(code, response))
            }
        } catch (e: UnknownHostException) {
            SendResult.Error("Нет подключения к интернету")
        } catch (e: ConnectException) {
            SendResult.Error("Нет подключения к интернету")
        } catch (e: SocketTimeoutException) {
            SendResult.Error("Превышено время ожидания ответа")
        } catch (e: IOException) {
            SendResult.Error("Сетевая ошибка: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    private fun mapError(code: Int, response: String): String {
        val json = runCatching { JSONObject(response) }.getOrNull()
        val description = json?.optString("description").orEmpty()
        return when {
            code == 401 || code == 404 -> "Неверный токен бота ($code)"
            code == 403 -> "Бот не может писать в этот чат: нажмите «Запустить» у бота или проверьте Chat ID"
            code == 413 || description.contains("too large", ignoreCase = true) ->
                "Файл слишком большой для Telegram"
            code == 429 -> {
                val wait = json?.optJSONObject("parameters")?.optInt("retry_after", 5) ?: 5
                "Слишком много запросов. Повторите через $wait с"
            }
            description.contains("chat not found", ignoreCase = true) ->
                "Чат не найден: проверьте Chat ID"
            description.contains("PHOTO_INVALID_DIMENSIONS", ignoreCase = true) ->
                "Недопустимые размеры изображения (сумма сторон не больше 10000 px, соотношение сторон не больше 20:1)"
            description.isNotBlank() -> "$description (код $code)"
            else -> "Ошибка Telegram API (код $code)"
        }
    }

    // ───────────────────────── подготовка изображений ─────────────────────────

    private fun prepareAll(resolver: ContentResolver, uris: List<Uri>): List<Prepared> {
        var total = 0L
        return uris.mapIndexed { i, uri ->
            val n = i + 1
            val p = try {
                prepareImage(resolver, uri)
            } catch (e: AttachmentException) {
                throw AttachmentException("Изображение $n: ${e.message}")
            } catch (e: SecurityException) {
                throw AttachmentException("Изображение $n: нет доступа к файлу, выберите его заново")
            } catch (e: IOException) {
                throw AttachmentException("Изображение $n: не удалось прочитать файл")
            } catch (e: OutOfMemoryError) {
                throw AttachmentException("Изображение $n: не хватает памяти для обработки")
            }
            total += p.bytes.size
            if (total > MAX_TOTAL_BYTES) {
                throw AttachmentException("Суммарный размер вложений больше 45 МБ")
            }
            p
        }
    }

    private fun prepareImage(resolver: ContentResolver, uri: Uri): Prepared {
        val mime = resolver.getType(uri)?.lowercase()
        // Telegram photo uploads are normalized to JPEG; keep an existing JPEG only
        // when it is already within the per-photo limit.
        val raw = if (mime == "image/jpeg") readLimited(resolver, uri, MAX_PHOTO_BYTES) else null
        if (raw != null) return Prepared(raw, "image/jpeg", "jpg")
        return reencodeAsJpeg(resolver, uri)
    }

    private fun readLimited(resolver: ContentResolver, uri: Uri, limit: Int): ByteArray? {
        val input = resolver.openInputStream(uri) ?: throw IOException("openInputStream returned null")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun reencodeAsJpeg(resolver: ContentResolver, uri: Uri): Prepared {
        for ((side, quality) in listOf(2560 to 88, 1600 to 80, 1080 to 75)) {
            val bmp = decodeScaled(resolver, uri, side)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            bmp.recycle()
            if (out.size() <= MAX_PHOTO_BYTES) return Prepared(out.toByteArray(), "image/jpeg", "jpg")
        }
        throw AttachmentException("файл слишком большой (лимит Telegram — 10 МБ)")
    }

    private fun decodeScaled(resolver: ContentResolver, uri: Uri, maxSide: Int): Bitmap {
        val source = ImageDecoder.createSource(resolver, uri)
        val decoded = try {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val longest = max(w, h)
                if (longest > maxSide) {
                    val k = maxSide.toFloat() / longest
                    decoder.setTargetSize(
                        (w * k).roundToInt().coerceAtLeast(1),
                        (h * k).roundToInt().coerceAtLeast(1)
                    )
                }
            }
        } catch (e: ImageDecoder.DecodeException) {
            throw AttachmentException("неподдерживаемый формат изображения")
        }
        if (!decoded.hasAlpha()) return decoded
        val flat = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            drawBitmap(decoded, 0f, 0f, null)
        }
        decoded.recycle()
        return flat
    }

    // ───────────────────────── multipart/form-data ─────────────────────────

    private class Multipart {
        private val boundary = "tgnote-" + UUID.randomUUID()
        private val parts = ArrayList<ByteArray>()
        private val closing = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)

        val contentType: String get() = "multipart/form-data; boundary=$boundary"

        fun field(name: String, value: String) {
            parts.add(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n")
                    .toByteArray(Charsets.UTF_8)
            )
            parts.add(value.toByteArray(Charsets.UTF_8))
            parts.add(CRLF)
        }

        fun file(name: String, filename: String, mime: String, bytes: ByteArray) {
            parts.add(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$filename\"\r\n" +
                    "Content-Type: $mime\r\n\r\n").toByteArray(Charsets.UTF_8)
            )
            parts.add(bytes)
            parts.add(CRLF)
        }

        fun length(): Long = parts.sumOf { it.size.toLong() } + closing.size

        fun writeTo(out: OutputStream) {
            for (p in parts) out.write(p)
            out.write(closing)
            out.flush()
        }
    }
}