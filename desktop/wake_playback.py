"""Private USB playback reference. Send only 12 log powers per 20 ms, never PCM."""
import base64
import ctypes as c
import os
from pathlib import Path
import struct
import subprocess
import sys
import threading
import time
import uuid


def powers(np, raw, rate, channels):
    # Match the phone's 50 Hz bins, scaling for the actual WASAPI mix rate.
    size = rate // 50
    frames = np.frombuffer(raw, dtype="<i2").reshape(5, size, channels).mean(axis=2)
    bins = np.fft.rfft(frames * np.hanning(size), axis=1)[:, 5:65]
    energy = (np.abs(bins) ** 2).reshape(5, 12, 5).sum(axis=2) * (320 / size) ** 2
    return (10 * np.log10(1 + energy)).astype("uint8").tobytes()


def render_state():
    # PortAudio caches its device list. Ask Windows if the default output changed.
    ole = c.windll.ole32
    ptr = c.c_void_p
    def guid(value):
        return c.create_string_buffer(uuid.UUID(value).bytes_le)
    def call(obj, slot, types=(), *args):
        table = c.cast(obj, c.POINTER(c.POINTER(ptr))).contents
        rc = c.WINFUNCTYPE(c.c_long, ptr, *types)(table[slot])(obj, *args)
        if rc < 0:
            raise OSError(rc)
    enum, device, key, volume = ptr(), ptr(), ptr(), ptr()
    try:
        rc = ole.CoCreateInstance(guid("bcde0395-e52f-467c-8e3d-c4579291692e"), None, 1,
                                  guid("a95664d2-9614-4f35-a746-de8db63617e6"), c.byref(enum))
        if rc:
            raise OSError(rc)
        call(enum, 4, (c.c_int, c.c_int, ptr), 0, 0, c.byref(device))
        call(device, 5, (ptr,), c.byref(key))
        call(device, 3, (ptr, c.c_uint, ptr, ptr),
             guid("5cdf2c82-841e-4546-9722-0cf74078229a"), 23, None, c.byref(volume))
        muted, level = c.c_int(), c.c_float()
        call(volume, 15, (ptr,), c.byref(muted))
        call(volume, 9, (ptr,), c.byref(level))
        return c.wstring_at(key), bool(muted.value or level.value <= 0)
    finally:
        if key:
            ole.CoTaskMemFree(key)
        for obj in (volume, device, enum):
            if obj:
                call(obj, 2)


def pump(pipe, stop, pa, np, allowed):
    initial, _ = render_state()
    with pa.PyAudio() as audio:
        dev = audio.get_default_wasapi_loopback()
        if not dev.get("isLoopbackDevice"):
            raise ValueError("not a render loopback")
        rate, channels = int(dev["defaultSampleRate"]), int(dev["maxInputChannels"])
        if not (16000 <= rate <= 192000 and 1 <= channels <= 16):
            raise ValueError("unsupported format")
        count = rate // 50 * 5
        stream = audio.open(format=pa.paInt16, channels=channels, rate=rate, input=True,
                            input_device_index=dev["index"], frames_per_buffer=count)
        try:
            seq = 0
            last = time.monotonic()
            while pipe.poll() is None and not stop.is_set() and allowed():
                now = time.monotonic()
                avail = stream.get_read_available()
                if avail >= count:
                    if avail > count * 3:
                        stream.read(avail - count, exception_on_overflow=False)
                        seq += 1
                    data = powers(np, stream.read(count, exception_on_overflow=False), rate, channels)
                elif now - last > 0.12:
                    # WASAPI may stop delivering samples when the output is silent.
                    data = bytes(60)
                else:
                    stop.wait(0.012)
                    continue
                device, muted = render_state()
                if device != initial:
                    break
                # Endpoint mute (including Handy dictation) may not mute WASAPI loopback.
                if muted:
                    data = bytes(60)
                # Windows adb shell treats binary 0x1a as EOF. Keep this line ASCII.
                pipe.stdin.write(base64.b64encode(struct.pack("<4sI", b"LPR1", seq) + data) + b"\n")
                pipe.stdin.flush()
                last = now
                seq += 1
        finally:
            stream.close()


def run(adb, present, stop, state, allowed):
    libs = state / "wake-libs"
    if libs.is_dir():
        sys.path.append(str(libs))
    try:
        import numpy as np
        import pyaudiowpatch as pa
    except (ImportError, OSError):
        (state / "wake-status.txt").write_text("missing playback dependencies")
        return
    ole = c.windll.ole32
    initialized = ole.CoInitializeEx(None, 0) in (0, 1)
    env = {k: v for k, v in os.environ.items() if k not in
           ("ADB_SERVER_SOCKET", "ANDROID_SERIAL", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT")}
    # -d selects a physical device only. Never open a socket on the LAN.
    script = (f'test "$(getprop ro.serialno)" = {adb[2]} && '
              'test "$(getprop sys.usb.state)" = linda,adb && '
              "run-as com.skycatslab.lindaai sh -c 'cd cache && test -p wake.ref && "
              "exec 3>wake.ref && echo READY && exec cat >&3'")
    try:
        while not stop.is_set():
            if not allowed() or not present("linda,adb"):
                stop.wait(2)
                continue
            pipe = None
            try:
                pipe = subprocess.Popen([adb[0], "-H", "127.0.0.1", "-P", "5037", "-d",
                                         "shell", "-T", script], stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                        creationflags=subprocess.CREATE_NO_WINDOW, env=env)
                if pipe.stdout.readline().strip() == b"READY":
                    (state / "wake-status.txt").write_text("USB playback reference connected")
                    pump(pipe, stop, pa, np, allowed)
            except Exception as exc:
                (state / "wake-status.txt").write_text("playback unavailable " + type(exc).__name__)
            finally:
                if pipe:
                    pipe.kill()
                    pipe.wait(timeout=3)
                    pipe.stdout.close()
                    try:
                        pipe.stdin.close()
                    except OSError:
                        pass
            stop.wait(1)
    finally:
        if initialized:
            ole.CoUninitialize()


def start(adb, present, state, allowed):
    stop = threading.Event()
    threading.Thread(target=run, args=(adb, present, stop, state, allowed),
                     name="JarvisPlayback", daemon=True).start()
    return stop
