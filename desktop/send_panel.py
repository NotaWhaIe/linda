"""Send one local preview through Linda's existing paired ADB transport."""
from pathlib import Path
from io import BytesIO
import base64
import ctypes
import shutil
import struct
import subprocess
import sys

from PIL import Image, ImageOps

ADB = r"C:\android_dev\platform-tools\adb.exe"
WIFI = "127.0.0.1:37562"
LIMIT = 6 * 1024 * 1024
# No file name, data or executable code from the selected file goes into the shell.
SINK = ("run-as com.skycatslab.lindaai sh -c "
        "'test -p cache/panel.pipe && base64 -d >cache/panel.pipe'")


def run(args, data=None, timeout=25):
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          timeout=timeout, check=True, creationflags=subprocess.CREATE_NO_WINDOW).stdout


def prepare(path):
    if not path.is_file() or path.stat().st_size > 160 * 1024 * 1024:
        raise ValueError("Выберите локальный файл до 160 МБ.")
    if path.suffix.lower() in (".webm", ".mov", ".mp4"):
        converter = shutil.which("ffmpeg.exe")
        if not converter:
            raise ValueError("Для видео нужен FFmpeg на ПК.")
        # Decode only video, with no audio, external resources or playlist formats.
        data = run([converter, "-v", "error", "-nostdin", "-protocol_whitelist", "file",
                    "-format_whitelist", "mov,matroska", "-i", str(path.resolve()),
                    "-map", "0:v:0", "-an", "-sn", "-dn", "-t", "10", "-vf",
                    "fps=10,scale=640:360:force_original_aspect_ratio=decrease",
                    "-c:v", "libwebp_anim", "-quality", "70", "-loop", "0",
                    "-f", "webp", "pipe:1"], timeout=45)
    else:
        with Image.open(path, formats=["JPEG", "PNG", "GIF", "WEBP"]) as image:
            if image.width * image.height > 40000000:
                raise ValueError("Фото больше 40 Мп.")
            if getattr(image, "is_animated", False):
                if image.format not in ("GIF", "WEBP") or max(image.size) > 1920 or (
                        image.width * image.height > 2073600 or path.stat().st_size > LIMIT):
                    raise ValueError("Для анимации нужен GIF или WebP до 6 МиБ и 1920 × 1080.")
                data = path.read_bytes()
            else:
                image.thumbnail((1600, 1600))
                im = ImageOps.exif_transpose(image).convert("RGBA")
                im.thumbnail((1600, 900) if im.width >= im.height else (900, 1600))
                out = BytesIO()
                im.save(out, "WEBP", quality=92)
                data = out.getvalue()
    if not 0 < len(data) <= LIMIT:
        raise ValueError("После обработки файл должен занимать не более 6 МиБ.")
    return data


def send(path):
    serial = Path(__file__).with_name("redmi.serial").read_text(encoding="ascii").strip()
    if not serial.isalnum():
        raise ValueError("Не задан серийный номер Redmi.")
    frame = prepare(path)
    for target in (serial, WIFI):
        command = [ADB, "-s", target, "shell", "-T"]
        try:
            actual = run(command + ["getprop ro.serialno"], timeout=5).strip()
        except subprocess.SubprocessError:
            continue
        if actual == serial.encode("ascii"):
            # The FIFO can survive an app crash or package replacement. Without
            # a reader even opening it will hang and can leave a stale writer.
            readers = run(command + [
                'pidof com.skycatslab.lindaai; ps -AT -o PID,TID,CMD | grep " LindaPanel$" || true'
            ], timeout=6).splitlines()
            if (not readers or not readers[0].isdigit() or
                    not any(row.split()[:1] == readers[:1] for row in readers[1:])):
                raise ValueError("Откройте Линду на Redmi и повторите отправку.")
            # Windows adb shell reads Ctrl-Z as EOF on binary stdin.
            raw = b"LPN1" + struct.pack(">I", len(frame)) + frame
            run(command + [SINK], base64.b64encode(raw))
            return
    raise ValueError("Нет связи с Redmi. Проверьте USB или Wi-Fi Линды.")


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2:
            raise ValueError("Выберите один файл в Проводнике и нажмите «Отправить → Линда».")
        send(Path(sys.argv[1]))
    except Exception as exc:
        message = (str(exc) if isinstance(exc, ValueError) else
                   "Не удалось отправить файл. Проверьте формат, связь и запуск Линды.")
        if sys.stderr is None:
            ctypes.windll.user32.MessageBoxW(0, message, "Линда · Экран ПК", 0x30)
        else:
            print(message, file=sys.stderr)
        sys.exit(1)
