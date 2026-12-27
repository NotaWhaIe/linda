"""Session camera for the paired Redmi. Device discovery does not start capture."""
import os
from pathlib import Path
import secrets
import subprocess
import threading
import time
import base64
import collections
import uuid
import winreg

PIPE = r'\\.\pipe\LindaRedmi-356bc143'
HOST = Path(os.environ['ProgramFiles']) / 'LindaRedmi' / 'RedmiHost.exe'
BLACK = bytes([16]) * (960 * 720) + bytes([128]) * (960 * 360)
DIRECT = Path(os.environ['LOCALAPPDATA']) / 'JarvisUSB' / 'RedmiDirect.dll'
ID = '{D56BB69C-9A6F-4334-9B99-B74C8E02C093}'
ROOT = 'Software\\Classes\\CLSID\\'
CATEGORY = ROOT + '{860BB310-5D01-11D0-BD3B-00A0C911CE86}\\Instance\\' + ID
# REGFILTER2, one output pin, MEDIATYPE_Video / MEDIASUBTYPE_NV12.
FILTER = base64.b64decode('AgAAAAAAIAABAAAAAAAAADBwaTMIAAAAAAAAAAEAAAAAAAAAAAAAADB0eTMAAAAAOAAAAEgAAAB2aWRzAAAQAIAAAKoAOJtxTlYxMgAAEACAAACqADibcQ==')


MIC_ID = '{60904D23-A434-4984-9336-54946DC09E12}'
MIC_CATEGORY = ROOT + '{33D9A762-90C8-11D0-BD43-00A0C911CE86}\\Instance\\' + MIC_ID
MIC_FILTER = FILTER[:56] + uuid.UUID('73647561-0000-0010-8000-00aa00389b71').bytes_le + uuid.UUID('00000001-0000-0010-8000-00aa00389b71').bytes_le


def register_direct(enabled, video=True):
    if video:
        set_filter(enabled, ID, CATEGORY, FILTER, 'webCameraRedmi')
    set_filter(enabled, MIC_ID, MIC_CATEGORY, MIC_FILTER, 'webMicrophoneRedmi')


def set_filter(enabled, clsid, category, descriptor, name):
    server = ROOT + clsid + '\\InprocServer32'
    if enabled:
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, server) as key:
            winreg.SetValueEx(key, '', 0, winreg.REG_SZ, str(DIRECT))
            winreg.SetValueEx(key, 'ThreadingModel', 0, winreg.REG_SZ, 'Both')
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, category) as key:
            winreg.SetValueEx(key, 'CLSID', 0, winreg.REG_SZ, clsid)
            winreg.SetValueEx(key, 'FilterData', 0, winreg.REG_BINARY, descriptor)
            winreg.SetValueEx(key, 'FriendlyName', 0, winreg.REG_SZ, name)
    else:
        for path in (category, server, ROOT + clsid):
            try:
                winreg.DeleteKey(winreg.HKEY_CURRENT_USER, path)
            except FileNotFoundError:
                pass


class Demand:
    def __init__(self):
        self.last = self.last_stream = -100.
        self.first = 0.
        self.count = 0
        self.token = '-'

    def sample(self, now):
        # Sparse probes must neither qualify nor extend an existing session.
        if now - self.last > .25:
            self.first = now
            self.count = 0
        self.last = now
        self.count += 1
        if self.count < 6 or now - self.first < .75:
            return
        if now - self.last_stream > 1.6:
            self.token = secrets.token_hex(8)
        self.last_stream = now

    def current(self, now):
        return self.token if now - self.last_stream <= 1.6 else '-'


class Camera:
    def __init__(self, state):
        self.state = state
        self.host = None
        self.demand = Demand()
        self.frame = (0., BLACK)
        self.wake = threading.Event()
        self.retry = 0.
        self.reader = None
        self.audio_reader = None
        self.samples = collections.deque(maxlen=4)
        self.audio_tick = None
        self.direct = False

    def cleanup_stale(self):
        # Recover per-user entries left by an interrupted Windows session.
        register_direct(False)

    def report(self, text):
        (self.state / 'camera-mf.txt').write_text(text + '\n')

    def connect(self):
        if self.running():
            return
        if time.monotonic() < self.retry:
            return
        if not HOST.exists() and not DIRECT.exists():
            return
        if not self.reader or not self.reader.is_alive():
            self.reader = threading.Thread(target=self.serve, name='FrameServer', daemon=True)
            self.reader.start()
        if DIRECT.exists() and (not self.audio_reader or not self.audio_reader.is_alive()):
            self.audio_reader = threading.Thread(target=self.serve, args=(True,), daemon=True)
            self.audio_reader.start()
        if not HOST.exists():
            register_direct(True)
            self.direct = True
            self.report('DirectShow ready')
            return
        self.retry = time.monotonic() + 15
        self.host = subprocess.Popen([str(HOST)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     creationflags=subprocess.CREATE_NO_WINDOW)
        result = self.host.stdout.readline().strip()
        self.report('Start ' + result.decode('ascii', 'replace'))
        if result != b'00000000':
            self.disconnect()
        elif DIRECT.exists():
            register_direct(True, video=False)

    def disconnect(self):
        if self.direct or self.host:
            register_direct(False)
        self.direct = False
        self.samples.clear()
        self.frame = (0., BLACK)
        if self.host:
            self.host.stdin.close()
            try:
                self.host.wait(4)
            except subprocess.TimeoutExpired:
                self.host.terminate()
            self.host.stdout.close()
            self.host = None
            self.retry = 0.

    def running(self):
        return self.direct or (self.host is not None and self.host.poll() is None)

    def request(self):
        return self.demand.current(time.monotonic()) if self.running() else '-'

    def send(self, image):
        self.frame = (time.monotonic(), image.tobytes())

    def serve(self, audio=False):
        import win32pipe as pipe
        import win32file as file
        import win32service as svc
        import win32security as security
        import pywintypes
        # Local pipe restricted to this account and Windows camera services.
        import win32api
        token = security.OpenProcessToken(win32api.GetCurrentProcess(), security.TOKEN_QUERY)
        sid = security.ConvertSidToStringSid(security.GetTokenInformation(token, security.TokenUser)[0])
        acl = pywintypes.SECURITY_ATTRIBUTES()
        acl.SECURITY_DESCRIPTOR = security.ConvertStringSecurityDescriptorToSecurityDescriptor(
            f'D:P(A;;GA;;;{sid})(A;;GR;;;LS)(A;;GR;;;SY)', 1)
        manager = svc.OpenSCManager(None, None, svc.SC_MANAGER_CONNECT)
        service = svc.OpenService(manager, 'FrameServer', svc.SERVICE_QUERY_STATUS)
        handle = pipe.CreateNamedPipe(PIPE.replace("LindaRedmi", "LindaMic") if audio else PIPE, pipe.PIPE_ACCESS_OUTBOUND | 0x80000,
            pipe.PIPE_TYPE_MESSAGE | pipe.PIPE_WAIT | 8, 1, 1920 if audio else len(BLACK), 0, 100, acl)
        pid = 0
        while True:
            try:
                try:
                    pipe.ConnectNamedPipe(handle, None)
                except pywintypes.error as e:
                    if e.winerror != 535:
                        raise
                if audio and self.running():
                    try:
                        stamp, pcm = self.samples.popleft()
                    except IndexError:
                        stamp, pcm = 0., b''
                    file.WriteFile(handle, pcm if time.monotonic() - stamp < .12 else bytes(1920))
                    file.FlushFileBuffers(handle)
                    if self.audio_tick:
                        self.audio_tick(time.monotonic())
                    continue
                client = pipe.GetNamedPipeClientProcessId(handle)
                if not self.running():
                    continue
                if not self.direct:
                    pid = svc.QueryServiceStatusEx(service)['ProcessId']
                if not self.direct and (not pid or client != pid):
                    self.report(f'Unexpected client {client} expected {pid}')
                    continue
                stamp, frame = self.frame
                file.WriteFile(handle, frame if time.monotonic() - stamp < .45 else BLACK)
                file.FlushFileBuffers(handle)
                previous = self.demand.token
                self.demand.sample(time.monotonic())
                if previous != self.demand.token:
                    self.wake.set()
            except pywintypes.error as e:
                if e.winerror not in (109, 232, 233):
                    self.report('pipe error ' + str(e.winerror))
                    time.sleep(.2)
            finally:
                try:
                    pipe.DisconnectNamedPipe(handle)
                except pywintypes.error:
                    pass
