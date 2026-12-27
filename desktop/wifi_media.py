"""Receive Linda media only while this PC has active capture clients."""
import ctypes
import io
import queue
import select
import socket
import struct
import sys
import threading
import time
import warnings
import winreg

import wifi_link as link
from redmi_mf import Camera, Demand, BLACK, DIRECT, CATEGORY, MIC_CATEGORY, register_direct
from webcam import receive

BASE = link.HOME
SERVER = (link.PHONE[0], 37563)
STOP = BASE / "stop-media"
CABLE = " (VB-Audio Virtual Cable)"


def register_if_missing(camera):
    # The legacy USB companion removes stale per-user filters at login. Either
    # process can start first. Never register until the TLS peer is verified.
    if not camera.direct:
        return
    for path in (CATEGORY, MIC_CATEGORY):
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, path):
                pass
        except FileNotFoundError:
            register_direct(True)
            break


class MicDemand:
    def __init__(self):
        self.last = self.good = -100.
        self.count = 0

    def tick(self, now):
        self.count = self.count + 1 if now - self.last < .095 else 1
        self.last = now
        if self.count >= 3:
            self.good = now

    def active(self, now):
        return now - self.good < .28


def decode_jpeg(payload, rotation):
    import numpy as np
    from PIL import Image
    if rotation not in (0, 90, 180, 270):
        raise ValueError("orientation")
    with Image.open(io.BytesIO(payload), formats=["JPEG"]) as image:
        if not (2 <= image.width <= 1920 and 2 <= image.height <= 1440):
            raise ValueError("dimensions")
        image = image.convert("YCbCr")
        if rotation:
            image = image.rotate(-rotation, expand=True)
        scale = min(960 / image.width, 720 / image.height)
        w, h = [max(2, int(dim * scale) & ~1) for dim in image.size]
        image = image.resize((w, h), Image.Resampling.BILINEAR)
        x, y = ((960-w)//2) & ~1, ((720-h)//2) & ~1
        pixels = np.asarray(image)
        chroma = np.asarray(image.resize((w//2, h//2), Image.Resampling.BOX))
        frame = np.frombuffer(BLACK, np.uint8).copy()
        frame[:960*720].reshape(720,960)[y:y+h,x:x+w] = 16 + (pixels[:,:,0].astype(np.uint16)*219//255)
        frame[960*720:].reshape(360,480,2)[y//2:(y+h)//2,x//2:(x+w)//2] = 16 + chroma[:,:,1:].astype(np.uint16)*224//255
        return frame


def wasapi_devices(sd):
    result = {}
    for i, d in enumerate(sd.query_devices()):
        if sd.query_hostapis(d["hostapi"])["name"] != "Windows WASAPI":
            continue
        if d["name"] == "CABLE Input" + CABLE and d["max_output_channels"] >= 2:
            result["render"] = i
        if d["name"] == "CABLE Output" + CABLE and d["max_input_channels"] >= 2:
            result["capture"] = i
    if len(result) != 2:
        raise OSError("VB-CABLE not available")
    return result


class Cable:
    def __init__(self):
        self.active = False
        self.packets = queue.Queue(5)
        self.available = False
        self.write_counter = 0

    def offer(self, pcm):
        if self.active and self.available:
            try:
                self.packets.put_nowait((time.monotonic(), pcm))
            except queue.Full:
                pass

    def render(self, out, frames, timing, flags):
        import numpy as np
        now = time.monotonic()
        while self.active and self.available and frames == 960:
            try:
                stamp, block = self.packets.get_nowait()
            except queue.Empty:
                break
            if now - stamp < .14:
                data = np.frombuffer(block, dtype="<i2")
                np.frombuffer(out, dtype="<i2").reshape(-1, 2)[:] = data[:, None]
                self.write_counter += 1
                return
        out[:] = bytes(len(out))

    def monitor(self):
        import comtypes
        import sounddevice as sd
        from pycaw.pycaw import AudioUtilities
        comtypes.CoInitialize()
        try:
            while not STOP.exists():
                try:
                    output = wasapi_devices(sd)["render"]
                    with warnings.catch_warnings():
                        warnings.simplefilter("ignore")
                        devices = AudioUtilities.GetAllDevices()
                    endpoint, = [d for d in devices if str(d.state).endswith(".Active")
                                 and d.FriendlyName == "CABLE Output" + CABLE]
                    manager = endpoint.AudioSessionManager
                    def requested():
                        sessions = manager.GetSessionEnumerator()
                        return self.available and any(sessions.GetSession(i).GetState() == 1
                                                      for i in range(sessions.GetCount()))
                    while not STOP.exists():
                        if not requested():
                            time.sleep(.09)
                            continue
                        # Never use the Windows default device. Only the exact cable endpoint.
                        if wasapi_devices(sd)["render"] != output:
                            raise OSError("endpoint changed")
                        with sd.RawOutputStream(device=output, channels=2, samplerate=48000,
                                                dtype="int16", blocksize=960, callback=self.render):
                            self.active = True
                            try:
                                while requested() and not STOP.exists():
                                    time.sleep(.09)
                            finally:
                                self.active = False
                except Exception as error:
                    self.active = False
                    print("VB-CABLE", type(error).__name__, flush=True)
                    time.sleep(5)
        finally:
            comtypes.CoUninitialize()


class Bridge:
    def __init__(self):
        self.camera = Camera(BASE)
        self.cable = Cable()
        self.mic = MicDemand()
        self.camera.audio_tick = self.mic.tick
        self.images = queue.Queue(1)
        self.video_count = self.audio_count = 0
        self.epoch = 0

    def convert(self):
        while not STOP.exists():
            try:
                epoch, stamp, jpeg, rotation = self.images.get(timeout=1)
                image = decode_jpeg(jpeg, rotation)
                if self.epoch == epoch and self.camera.request() != "-" and time.monotonic() - stamp < .4:
                    self.camera.send(image)
                    self.video_count += 1
            except queue.Empty:
                pass
            except Exception as error:
                print("video", type(error).__name__, flush=True)

    def serve(self, tls):
        self.camera.demand = Demand()
        self.camera.connect()
        self.cable.available = True
        pending = bytearray()
        next_tick = 0.
        registry_check = 0.
        mask = 0
        while not STOP.exists():
            now = time.monotonic()
            if now >= next_tick:
                if link.wired() or (BASE / "stop").exists():
                    return
                if now >= registry_check:
                    register_if_missing(self.camera)
                    registry_check = now + 15
                video = self.camera.request() != "-"
                audio = self.mic.active(now) or self.cable.active
                new = int(audio) | (2 if video else 0)
                if mask != new:
                    print("demand", new, "video", self.video_count, "pcm", self.audio_count,
                          "cable", self.cable.write_counter, flush=True)
                    if not video:
                        self.epoch += 1
                        self.camera.frame = (0., BLACK)
                    if not audio:
                        pending.clear()
                        self.camera.samples.clear()
                mask = new
                tls.sendall(bytes([mask]))
                next_tick = now + .12
            if not tls.pending() and not select.select([tls], [], [], max(0., next_tick - time.monotonic()))[0]:
                continue
            tag = receive(tls, 1)[0]
            if tag == 1:
                block = receive(tls, 960)
                if mask & 1:
                    pending.extend(block)
                    if len(pending) == 1920:
                        pcm = bytes(pending)
                        pending.clear()
                        self.audio_count += 1
                        if self.mic.active(time.monotonic()):
                            self.camera.samples.append((time.monotonic(), pcm))
                        self.cable.offer(pcm)
            elif tag == 2:
                rotation, size = struct.unpack(">II", receive(tls, 8))
                if not 0 < size <= 524288:
                    raise ValueError("length")
                payload = receive(tls, size)
                if mask & 2:
                    try:
                        self.images.put_nowait((self.epoch, time.monotonic(), payload, rotation))
                    except queue.Full:
                        pass
            else:
                raise ValueError("packet")

    def run(self):
        threading.Thread(target=self.convert, daemon=True).start()
        threading.Thread(target=self.cable.monitor, daemon=True).start()
        while not STOP.exists():
            try:
                if not link.wired() and not (BASE / "stop").exists():
                    with socket.create_connection(SERVER, 3, (link.PC, 0)) as raw:
                        with link.authenticate(raw, BASE, b"LAV1") as tls:
                            tls.settimeout(2)
                            tls.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                            self.serve(tls)
            except (OSError, EOFError, ValueError) as error:
                print(type(error).__name__, flush=True)
            finally:
                self.epoch += 1
                self.cable.available = False
                self.camera.disconnect()
            time.sleep(3)


if __name__ == "__main__":
    sys.path.insert(0, str(BASE / "media-libs"))
    import numpy
    import sounddevice
    import comtypes
    import PIL.Image
    kernel = ctypes.windll.kernel32
    kernel.CreateMutexW.restype = ctypes.c_void_p
    mutex = kernel.CreateMutexW(None, False, "Local\\LindaWifiMedia")
    if mutex and kernel.GetLastError() != 183 and DIRECT.is_file():
        Bridge().run()
