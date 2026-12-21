"""Receive a user-initiated camera session from the paired phone over USB."""
import re
from contextlib import contextmanager
import socket
import struct
import subprocess
import threading
import time

WIDTH, HEIGHT = 960, 720


def convert(data, width, height, rotation):
    """Unmirrored NV21 to fixed NV12, rotating chroma pairs as units."""
    import numpy as np
    raw = np.frombuffer(data, dtype=np.uint8)
    y = raw[:width * height].reshape(height, width)
    uv = raw[width * height:].reshape(height // 2, width // 2, 2)[:, :, ::-1]
    result = np.empty(WIDTH * HEIGHT * 3 // 2, dtype=np.uint8)
    for plane, target, black in (
        (y, result[:WIDTH * HEIGHT].reshape(HEIGHT, WIDTH), 16),
        (uv, result[WIDTH * HEIGHT:].reshape(HEIGHT // 2, WIDTH // 2, 2), 128),
    ):
        plane = np.rot90(plane, -rotation // 90)
        if plane.shape == target.shape:
            target[:] = plane
            continue
        h, w = plane.shape[:2]
        th, tw = target.shape[:2]
        scale = min(th / h, tw / w)
        dh, dw = max(1, round(h * scale)), max(1, round(w * scale))
        top, left = (th - dh) // 2, (tw - dw) // 2
        target.fill(black)
        target[top:top+dh, left:left+dw] = plane[
            (np.arange(dh) * h // dh)[:, None], np.arange(dw) * w // dw]
    return result


def receive(sock, size):
    data = bytearray(size)
    view = memoryview(data)
    while view:
        count = sock.recv_into(view)
        if not count:
            raise EOFError
        view = view[count:]
    return data


@contextmanager
def output(device):
    if device:
        if not device.running():
            raise ConnectionAbortedError
        yield device
    else:
        import pyvirtualcam as virtual
        with virtual.Camera(width=WIDTH, height=HEIGHT, fps=15, fmt=virtual.PixelFormat.NV12,
                            backend="obs") as camera:
            yield camera


def microphone(local, secret, state, done, device):
    """Mono PCM16. Keep at most 80 ms, never write audio to a file or speakers."""
    log = state / 'microphone.txt'
    try:
        with socket.create_connection(('127.0.0.1', local), timeout=3) as audio:
            audio.settimeout(2)
            audio.sendall(secret.encode('ascii') + b'M')
            packets = 0
            while not done.is_set() and not (state / 'stop').exists():
                pcm = receive(audio, 1920)
                if done.is_set() or not device.running():
                    break
                device.samples.append((time.monotonic(), pcm))
                packets += 1
                if packets == 1:
                    audio.sendall(b'+')
                if packets == 1 or packets % 250 == 0:
                    log.write_text(f'PCM 48000 packets={packets}\n')
    except (OSError, EOFError):
        pass
    finally:
        device.samples.clear()
        log.write_text('off\n')


def stream(sock, secret, state, device=None, local=None):
    import numpy as np
    sock.settimeout(12)
    sock.sendall(secret.encode('ascii'))
    with output(device) as camera:
        done = threading.Event()
        audio = None
        name = ('DirectShow' if device.direct else 'MF') if camera is device else 'OBS'
        count = 0
        start = time.monotonic()
        try:
            while not (state / 'stop').exists():
                width, height, rotation = struct.unpack('!III', receive(sock, 12))
                if (not 2 <= width <= 1920 or not 2 <= height <= 1440 or
                        (width | height) & 1 or rotation not in (0, 90, 180, 270)):
                    raise ValueError('frame')
                frame = receive(sock, width * height * 3 // 2)
                camera.send(convert(frame, width, height, rotation))
                sock.sendall(b'+')
                if count == 0 and local and device and device.audio_reader and device.audio_reader.is_alive():
                    audio = threading.Thread(target=microphone, args=(local, secret, state, done, device), daemon=True)
                    audio.start()
                count += 1
                if count == 1 or count % 60 == 0:
                    elapsed = time.monotonic() - start
                    (state / 'webcam.txt').write_text(
                        f'{name} {width}x{height} rotation={rotation} frames={count} seconds={elapsed:.1f}\n')
        finally:
            done.set()
            black = np.full(WIDTH * HEIGHT * 3 // 2, 128, np.uint8)
            black[:WIDTH * HEIGHT] = 16
            camera.send(black)
            if audio:
                audio.join(timeout=2.5)


class Receiver:
    def __init__(self, adb, state, device=None):
        self.device = device
        self.adb = adb
        self.state = state
        self.worker = None
        self.last = None

    def request(self, line):
        match = re.fullmatch(r'CAM ([0-9]{1,5}) ([a-f0-9]{32})', line)
        if not match or not 0 < int(match[1]) <= 65535 or self.last == match[2]:
            return
        if self.worker and self.worker.is_alive():
            return
        self.last = match[2]
        self.worker = threading.Thread(target=self.run, args=match.groups(), daemon=True)
        self.worker.start()

    def forward(self, *args):
        return subprocess.check_output(self.adb + ['forward', *args], timeout=6,
            stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW).decode().strip()

    def run(self, port, secret):
        result = 'off'
        try:
            local = int(self.forward('tcp:0', 'tcp:' + port))
            try:
                with socket.create_connection(('127.0.0.1', local), timeout=4) as sock:
                    stream(sock, secret, self.state, self.device, local)
            finally:
                self.forward('--remove', f'tcp:{local}')
        except (EOFError, ConnectionResetError, ConnectionAbortedError):
            pass
        except ModuleNotFoundError as error:
            result = 'missing module ' + str(error.name)
        except Exception as error:
            result = 'error ' + type(error).__name__
        (self.state / 'webcam.txt').write_text(result + '\n')
