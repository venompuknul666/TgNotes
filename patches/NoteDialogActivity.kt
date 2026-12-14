package com.example.tgnote

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

private val TgBlue = Color(0xFF229ED9)
private const val MAX_CHARS = TelegramClient.MAX_TEXT_LENGTH
private const val MAX_IMAGES = TelegramClient.MAX_IMAGES

private val UriListSaver = listSaver<List<Uri>, String>(
    save = { list -> list.map { it.toString() } },
    restore = { list -> list.map { Uri.parse(it) } }
)

class NoteDialogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppTheme { NoteOverlay(onClose = { finish() }) }
        }
    }
}

@Composable
private fun NoteOverlay(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }

    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var images by rememberSaveable(stateSaver = UriListSaver) {
        mutableStateOf(emptyList<Uri>())
    }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val enterSends = remember { AppSettings.isEnterSends(context) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)
    ) { picked ->
        if (picked.isNotEmpty()) {
            picked.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            val merged = (images + picked).distinct()
            error = if (merged.size > MAX_IMAGES) "Можно прикрепить не более $MAX_IMAGES изображений" else null
            images = merged.take(MAX_IMAGES)
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboard?.show()
    }

    val hasContent = field.text.isNotBlank() || images.isNotEmpty()
    val captionOverflow = images.isNotEmpty() &&
        field.text.trim().length > TelegramClient.MAX_CAPTION_LENGTH

    fun send() {
        val text = field.text.trim()
        if ((text.isEmpty() && images.isEmpty()) || sending) return
        sending = true
        error = null
        val toSend = images.toList()
        scope.launch {
            val result = try {
                val config = AppSettings.load(context)
                if (!config.isComplete) {
                    SendResult.Error("Сначала укажите токен бота и Chat ID в настройках приложения")
                } else {
                    TelegramClient.send(context, config.token, config.chatId, text, toSend)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SendResult.Error("Не удалось отправить: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                sending = false
            }
            when (result) {
                is SendResult.Success -> {
                    Toast.makeText(context, "Отправлено", Toast.LENGTH_SHORT).show()
                    onClose()
                }
                is SendResult.Error -> {
                    if (result.attachmentsSent) images = emptyList()
                    error = result.message
                }
            }
        }
    }

    fun paste() {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
        if (clip.isNullOrEmpty()) {
            error = "Буфер обмена пуст"
            return
        }
        val sel = field.selection
        val room = MAX_CHARS - (field.text.length - (sel.max - sel.min))
        if (room <= 0) {
            error = "Достигнут предел $MAX_CHARS символов"
            return
        }
        val piece = clip.takeSafe(room)
        field = TextFieldValue(
            text = field.text.replaceRange(sel.min, sel.max, piece),
            selection = TextRange(sel.min + piece.length)
        )
        error = if (piece.length < clip.length) "Вставлено не полностью: лимит $MAX_CHARS символов" else null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                enabled = !sending,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClose
            )
            .systemBarsPadding()
            .imePadding()
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .pointerInput(Unit) { detectTapGestures { } },
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f)
            )
        ) {
            Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 16.dp)) {

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier.size(32.dp).clip(CircleShape).background(TgBlue),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "В Telegram • Заметка",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onClose, enabled = !sending) {
                        Icon(Icons.Default.Close, contentDescription = "Закрыть")
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = 8.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    OutlinedTextField(
                        value = field,
                        onValueChange = { v ->
                            field = if (v.text.length > MAX_CHARS) v.copy(text = v.text.takeSafe(MAX_CHARS)) else v
                            error = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .onPreviewKeyEvent { e ->
                                val isEnter = e.key == Key.Enter || e.key == Key.NumPadEnter
                                if (e.type == KeyEventType.KeyDown && isEnter &&
                                    (e.isCtrlPressed || (enterSends && !e.isShiftPressed))
                                ) {
                                    send(); true
                                } else false
                            },
                        shape = RoundedCornerShape(20.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TgBlue,
                            cursorColor = TgBlue
                        ),
                        placeholder = { Text("Заметка…") },
                        minLines = 3,
                        maxLines = 8,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = if (enterSends) ImeAction.Send else ImeAction.Default
                        ),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        isError = error != null,
                        supportingText = error?.let { msg -> { Text(msg) } }
                    )

                    if (captionOverflow) {
                        Text(
                            "Текст длиннее ${TelegramClient.MAX_CAPTION_LENGTH} символов: он уйдёт отдельным сообщением после фото",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 4.dp)
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (images.size < MAX_IMAGES) {
                            item(key = "add") {
                                AddSlot(enabled = !sending) {
                                    picker.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                }
                            }
                        }
                        items(images, key = { it.toString() }) { uri ->
                            Thumbnail(uri = uri, enabled = !sending) {
                                images = images - uri
                                error = null
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = { paste() },
                        enabled = !sending,
                        colors = ButtonDefaults.textButtonColors(contentColor = TgBlue)
                    ) {
                        Text("Вставить из буфера")
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${field.text.length} / $MAX_CHARS",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (field.text.length >= MAX_CHARS) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(12.dp))
                    FilledIconButton(
                        onClick = { send() },
                        enabled = !sending && hasContent,
                        modifier = Modifier.size(52.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = TgBlue,
                            contentColor = Color.White,
                            disabledContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        )
                    ) {
                        if (sending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                        } else {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Отправить")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddSlot(enabled: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .size(72.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(enabled = enabled, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(Icons.Default.Add, contentDescription = null, tint = TgBlue)
        Text("Добавить", style = MaterialTheme.typography.labelSmall, color = TgBlue)
    }
}

@Composable
private fun Thumbnail(uri: Uri, enabled: Boolean, onRemove: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(initialValue = null, uri) {
        value = withContext(Dispatchers.IO) { decodeThumbnail(context, uri) }
    }
    Box(Modifier.size(72.dp)) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
        ) {
            bitmap?.let {
                Image(
                    bitmap = it,
                    contentDescription = "Вложение",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.6f))
                .clickable(enabled = enabled, onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = "Удалить",
                tint = Color.White,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

private fun decodeThumbnail(context: Context, uri: Uri, target: Int = 240): ImageBitmap? = try {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val w = info.size.width
        val h = info.size.height
        val k = max(w, h) / target.toFloat()
        if (k > 1f) {
            decoder.setTargetSize(
                (w / k).roundToInt().coerceAtLeast(1),
                (h / k).roundToInt().coerceAtLeast(1)
            )
        }
    }.asImageBitmap()
} catch (e: Exception) {
    null
}

private fun String.takeSafe(n: Int): String {
    if (length <= n) return this
    var end = n
    if (end > 0 && this[end - 1].isHighSurrogate()) end--
    return substring(0, end)
}