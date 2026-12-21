"""Personal Windows x64 bridge for the paired Redmi. No access to other desk features."""
import ctypes
import os
from pathlib import Path
import subprocess
import sys
import threading
import redmi_mf
from webcam import Receiver


def run(stop):
    kernel = ctypes.windll.kernel32
    kernel.CreateMutexW.restype = ctypes.c_void_p
    lock = kernel.CreateMutexW(None, False, "Local\\LindaDeskLink")
    if not lock or kernel.GetLastError() == 183:
        print("Jarvis USB уже запущен.")
        return
    folder = Path(sys.executable).parent if getattr(sys, 'frozen', False) else Path(__file__).parent
    redmi_mf.DIRECT = folder / 'RedmiDirect.dll'
    state = Path(os.environ["LOCALAPPDATA"]) / "JarvisUSB"
    state.mkdir(exist_ok=True)
    (state / "stop").unlink(missing_ok=True)
    serial = (folder / "redmi.serial").read_text(encoding="ascii").strip()
    if not serial.isalnum():
        raise ValueError("Invalid Redmi serial")
    adb = [str(folder / 'adb.exe'), '-s', serial]
    if not redmi_mf.DIRECT.is_file() or not Path(adb[0]).is_file():
        raise FileNotFoundError("Распакуйте архив целиком.")
    camera = redmi_mf.Camera(state)
    camera.cleanup_stale()
    receiver = Receiver(adb, state, camera)
    previous = None
    try:
        while not stop.is_set() and not (state / 'stop').exists():
            try:
                demand = camera.request()
                script = ("cd cache || exit 1; "
                          "if test -f webcam.request; then head -c 64 webcam.request; fi; "
                          f"echo $(date +%s) {demand} > webcam.new && mv webcam.new webcam.status")
                reply = subprocess.check_output(adb + ['shell', "run-as com.skycatslab.lindaai sh -c '" + script + "'"],
                    timeout=5, creationflags=subprocess.CREATE_NO_WINDOW,
                    stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL).decode('ascii').strip()
                camera.connect()
                receiver.request(reply)
                status = 'Подключено. В Линде доступны камера и микрофон DirectShow.'
            except (OSError, UnicodeError, subprocess.SubprocessError):
                camera.disconnect()
                status = 'Ожидаю Redmi. Проверьте USB и разрешение отладки на телефоне.'
            if previous != status:
                print(status, flush=True)
                previous = status
            stop.wait(1)
    finally:
        camera.disconnect()
        if receiver.worker and receiver.worker.is_alive():
            (state / 'stop').touch()
            receiver.worker.join(5)


if __name__ == '__main__':
    import numpy
    import encodings.idna
    stop = threading.Event()
    print('webCameraRedmi / webMicrophoneRedmi. Enter — завершить.')
    def wait_for_enter():
        try:
            sys.stdin.readline()
        finally:
            stop.set()
    threading.Thread(target=wait_for_enter, daemon=True).start()
    try:
        run(stop)
    except KeyboardInterrupt:
        stop.set()
