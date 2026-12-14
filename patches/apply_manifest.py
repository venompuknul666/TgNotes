import re
from pathlib import Path

manifest = Path("TgNote/app/src/main/AndroidManifest.xml")
text = manifest.read_text(encoding="utf-8")
pattern = re.compile(r'<activity\b(?=[^>]*android:name=["\']\.NoteDialogActivity["\'])[^>]*/>', re.S)
match = pattern.search(text)
if not match:
    raise SystemExit("Не найдена декларация .NoteDialogActivity в AndroidManifest.xml")
tag = match.group(0)
value = "orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|uiMode"
if re.search(r'android:configChanges=["\'][^"\']*["\']', tag):
    tag = re.sub(r'android:configChanges=["\'][^"\']*["\']',
                 'android:configChanges="' + value + '"', tag)
else:
    tag = tag[:-2] + ' android:configChanges="' + value + '" />'
text = text[:match.start()] + tag + text[match.end():]
manifest.write_text(text, encoding="utf-8")
