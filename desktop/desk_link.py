"""Windows USB companion for LindaAI. No network service or arbitrary commands."""
import ctypes as c
import json
import os
from pathlib import Path
import secrets
import re
import shutil
import subprocess
import time
import sys
import winreg
import threading
from webcam import Receiver
from redmi_mf import Camera

serial = (Path(__file__).resolve().parent / "redmi.serial").read_text(encoding="ascii").strip()
if not serial.isalnum():
    raise ValueError("Invalid Redmi serial")
ADB = [r"C:\android_dev\platform-tools\adb.exe", "-s", serial]
USB_ID = "USB\\VID_2717&PID_FF08\\" + ADB[2]
SYSTEM = Path(os.environ["SystemRoot"]) / "System32"
APPS = {"CALC": SYSTEM / "calc.exe", "NOTEPAD": SYSTEM / "notepad.exe"}
STATE = Path(os.environ["LOCALAPPDATA"]) / "JarvisUSB"
KERNEL = c.windll.kernel32


def weekly_quota(data, now):
    """Use a single Codex server snapshot. The weekly bucket can be in either slot."""
    buckets = data.get("rateLimitsByLimitId")
    limits = data.get("rateLimits") if buckets is None else buckets.get("codex")
    if not isinstance(limits, dict) or limits.get("limitId") != "codex":
        return None
    weekly = [win for win in (limits.get("primary"), limits.get("secondary"))
              if isinstance(win, dict) and win.get("windowDurationMins") == 10080]
    if len(weekly) != 1:
        return None
    used, reset = weekly[0].get("usedPercent"), weekly[0].get("resetsAt")
    if (type(used) in (int, float) and 0 <= used <= 100
            and type(reset) is int and now < reset <= now + 604860):
        return round(100 - used), reset
    return None


def read_limits():
    # Resolve the current packaged executable after Store updates, including at logon.
    location = subprocess.check_output([
        str(SYSTEM / "WindowsPowerShell/v1.0/powershell.exe"), "-NoProfile", "-NonInteractive",
        "-Command", "(Get-AppxPackage OpenAI.Codex).InstallLocation"
    ], timeout=12, creationflags=subprocess.CREATE_NO_WINDOW, stderr=subprocess.DEVNULL).decode().strip()
    if not Path(location).is_absolute():
        raise ValueError("Codex package unavailable")
    exe = Path(location) / "app/resources/codex.exe"
    with subprocess.Popen([str(exe), "app-server"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW) as proc:
        def send(**request):
            proc.stdin.write(json.dumps(request).encode() + b"\n")
            proc.stdin.flush()

        timer = threading.Timer(20, proc.kill)
        timer.start()
        try:
            send(method="initialize", id=1, params=dict(clientInfo=dict(name="linda_clock", version="1.0"),
                                                       capabilities=dict(experimentalApi=True)))
            for line in proc.stdout:
                reply = json.loads(line)
                if reply.get("id") == 1:
                    send(method="initialized")
                    send(method="account/rateLimits/read", id=2)
                elif reply.get("id") == 2:
                    return reply["result"]
            raise ValueError("No limit response")
        finally:
            timer.cancel()
            proc.terminate()


def reset_fields(data, now):
    count = data["availableCount"]
    credits = [c for c in data.get("credits", []) if c.get("status") == "available"]
    if type(count) is not int or count != len(credits) or count > 999:
        return "- -"
    active = 0
    nearest = None
    for credit in credits:
        if credit.get("resetType") != "codexRateLimits":
            continue
        expiry = credit.get("expiresAt")
        if expiry is not None:
            if type(expiry) is not int:
                return "- -"
            if expiry <= now:
                continue
            if nearest is None or expiry < nearest:
                nearest = expiry
        active += 1
    return f"{active} {nearest or '-'}"


class ClockQuota:
    def __init__(self):
        self.sample = (None, None)
        self.stop = threading.Event()

    def refresh(self):
        # Session files can belong to another account or contain a previous
        # window. Never splice them into the active account's usage display.
        while not self.stop.is_set():
            try:
                data = read_limits()
                quota = weekly_quota(data, time.time())
                self.sample = quota, data.get("rateLimitResetCredits")
            except (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.SubprocessError):
                self.sample = None, None
                quota = None
            # Refresh at the boundary, never synthesize a new week or 100%.
            delay = min(120, max(5, quota[1] - time.time() + 1)) if quota else 30
            self.stop.wait(delay)

    def fields(self, now):
        sample, credits = self.sample
        quota = f"{sample[0]} {sample[1]}" if sample and now < sample[1] <= now + 604860 else "- -"
        try:
            spares = reset_fields(credits, now)
        except (KeyError, TypeError, AttributeError):
            spares = "- -"
        return f"{quota} {spares}"


def cpu_times():
    idle, kernel, user = (c.c_uint64() for _ in range(3))
    if not KERNEL.GetSystemTimes(c.byref(idle), c.byref(kernel), c.byref(user)):
        raise c.WinError()
    return idle.value, kernel.value + user.value


def memory():
    info = (c.c_uint32 * 16)()
    info[0] = c.sizeof(info)
    if not KERNEL.GlobalMemoryStatusEx(info):
        raise c.WinError()
    return info[1]


def sensor_value(name, maximum):
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Volatile Environment\JarvisSensors") as key:
            reading = winreg.QueryValueEx(key, name)[0]
        stamp, value = map(int, reading.split())
        if 0 <= time.time() - stamp <= 15 and 1 <= value <= maximum:
            return str(value)
    except (OSError, ValueError, AttributeError, TypeError):
        pass
    return "-"


def cpu_temperature():
    return sensor_value("CPU", 125)


def legion_mode():
    return sensor_value("LegionMode", 3)


def disk_c():
    try:
        total, _, free = shutil.disk_usage("C:\\")
    except OSError:
        return "- -"
    if not 0 <= free <= total or total == 0:
        return "- -"
    return f"{round(100 * (total - free) / total)} {free // (1 << 30)}"


class GpuMemory(c.Structure):
    _fields_ = [(name, c.c_ulonglong) for name in ("total", "free", "used")]


def gpu():
    load = temp = vram = "-"
    try:
        lib = c.WinDLL(str(SYSTEM / "nvml.dll"))
        dev = c.c_void_p()
        if lib.nvmlInit_v2() != 0:
            return load, temp, vram
        try:
            values = (c.c_uint * 2)()
            degrees = c.c_uint()
            if not lib.nvmlDeviceGetHandleByIndex_v2(0, c.byref(dev)):
                if not lib.nvmlDeviceGetUtilizationRates(dev, c.byref(values)):
                    load = str(values[0])
                if not lib.nvmlDeviceGetTemperature(dev, 0, c.byref(degrees)) and 1 <= degrees.value <= 125:
                    temp = str(degrees.value)
                mem = GpuMemory()
                if not lib.nvmlDeviceGetMemoryInfo(dev, c.byref(mem)) and 0 <= mem.used <= mem.total and mem.total:
                    vram = str(round(100 * mem.used / mem.total))
        finally:
            lib.nvmlShutdown()
    except (OSError, AttributeError):
        pass
    return load, temp, vram


# Optional companion for the private kernel lab. No keys are created at startup.
# Test VID/PID 1209:0002 is non-unique and must never ship.
CHALLENGE = re.compile(r"LindaUSB1\.(stock|usb)\.([A-Za-z0-9_-]{32})\.([A-Za-z0-9_-]{32})")


def present_usb(profile):
    instance = USB_ID if profile == "adb" else "USB\\VID_1209&PID_0002\\" + ADB[2]
    node = c.c_uint32()
    return c.windll.cfgmgr32.CM_Locate_DevNodeW(c.byref(node), instance, 0) == 0


def local_adb(*args):
    env = {k: v for k, v in os.environ.items()
           if k not in ("ADB_SERVER_SOCKET", "ANDROID_SERIAL", "ANDROID_ADB_SERVER_ADDRESS",
                        "ANDROID_ADB_SERVER_PORT")}
    return subprocess.check_output(
        [ADB[0], "-H", "127.0.0.1", "-P", "5037", *args],
        env=env, stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=3,
        creationflags=subprocess.CREATE_NO_WINDOW).decode("ascii")


def usb_transport():
    ids = []
    for line in local_adb("devices", "-l").splitlines():
        fields = line.split()
        if fields[:2] == [ADB[2], "device"]:
            ids.extend(f[13:] for f in fields if re.fullmatch(r"transport_id:[1-9][0-9]*", f))
    if len(ids) != 1 or local_adb("-d", "get-serialno").strip() != ADB[2]:
        raise ValueError("ambiguous USB transport")
    return ids[0]


def proof_shell(profile, script):
    # -d excludes TCP. Check serial and current profile inside the same shell too.
    return local_adb("-d", "shell", "-T",
        f'test "$(getprop ro.serialno)" = {ADB[2]} && '
        f'test "$(getprop sys.usb.config)" = {profile} && '
        f'test "$(getprop sys.usb.state)" = {profile} && '
        "run-as com.skycatslab.lindaai sh -c 'cd cache && " + script + "'")


def sign_challenge(message):
    if not CHALLENGE.fullmatch(message):
        raise ValueError("unexpected challenge")
    return subprocess.check_output(
        [str(SYSTEM / "WindowsPowerShell/v1.0/powershell.exe"), "-NoProfile", "-NonInteractive",
         "-File", str(Path(__file__).with_name("Jarvis-Proof.ps1")), "-Challenge", message],
        stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=4,
        creationflags=subprocess.CREATE_NO_WINDOW).decode("ascii").strip()


class UsbProof:
    def __init__(self):
        self.stock = self.active = None
        self.active_at = None

    def playback_allowed(self):
        return (self.active is not None and self.active_at is not None
                and time.monotonic() - self.active_at < 20)

    def respond(self):
        stock, active = present_usb("adb"), present_usb("linda,adb")
        if stock == active:
            return
        profile = "adb" if stock else "linda,adb"
        transport = usb_transport()
        # A query is always made through the same serial/profile-checked USB transport.
        # Old phones and the initial stock handshake still publish a file.
        query = ('{ exec 3<>desk.out; echo Q 1<>desk.pipe; '
                 'read -r -t 1 m <&3 && echo -n "$m"; }')
        read = "head -c 100 jarvis.challenge"
        if not stock:
            read = ('{ if test -p desk.out && test -p desk.pipe && '
                    f'm=$({query}) && test -n "$m"; then echo -n "RAM:$m"; '
                    'else head -c 100 jarvis.challenge; fi; }')
        message = proof_shell(profile, read)
        ram = not stock and message.startswith("RAM:")
        if ram:
            message = message[4:]
        match = CHALLENGE.fullmatch(message)
        if not match:
            return
        phase, session, token = match.groups()
        if stock != (phase == "stock"):
            return
        now = time.monotonic()
        if not stock:
            if not self.stock or self.stock[0] != session or self.stock[1] == transport:
                return
            if self.active is None and now - self.stock[2] > 45:
                return
            if self.active is not None and self.active != transport:
                return
        signature = sign_challenge(message)
        if not re.fullmatch(r"[a-zA-Z0-9+/]{342}==", signature):
            return
        if not present_usb(profile) or usb_transport() != transport:
            return
        # The response is unique to this one token. Never write status as a proof.
        if ram:
            proof_shell(profile, f'test -p desk.out && test -p desk.pipe && '
                        f'test "$({query})" = "{message}" && '
                        f'echo R {token} {signature} 1<>desk.pipe')
        else:
            proof_shell(profile, f'test "$(head -c 100 jarvis.challenge)" = "{message}" && '
                        f'printf %s {signature} > jarvis.tmp && mv jarvis.tmp jarvis.{token}')
        if stock:
            self.stock, self.active = (session, transport, now), None
        else:
            self.active = transport
            self.active_at = time.monotonic()


def exchange(status, demand="-"):
    # Status is built locally from numbers and a fresh random challenge.
    # Never substitute phone output into a command or executable path.
    script = (
        "cd cache || exit 1; "
        "if test -f webcam.request; then head -c 64 webcam.request; echo; fi; "
        "if test -f desk.request; then head -c 64 desk.request; rm -f desk.request; fi; "
        # Only a paired kernel listens. An orphaned pipe after a rollback must time out.
        # Camera state already travels over USB. Older releases require both files.
        'if test -p desk.pipe && '
        f'toybox timeout -s KILL 0.4 sh -c "echo D2 {status} >desk.pipe" 2>/dev/null; then :; '
        'else '
        f'echo $(date +%s) {demand} > webcam.new && mv webcam.new webcam.status; '
        f'echo {status} > desk.new && mv desk.new desk.status; fi'
    )
    return subprocess.check_output(
        ADB + ["shell", "run-as com.skycatslab.lindaai sh -c '" + script + "'"],
        stderr=subprocess.DEVNULL, timeout=6, creationflags=subprocess.CREATE_NO_WINDOW,
    ).decode("ascii").strip()


def estimate_capacity(samples):
    """Integrate current between observed percentage transitions on battery."""
    prev = start = None
    area = 0
    best = None
    for line in samples.splitlines():
        try:
            t, pct, ua, temp = map(int, line.split())
        except ValueError:
            prev = start = None
            continue
        if not (0 <= pct <= 100 and -8000000 <= ua <= 0 and 150 <= temp <= 400):
            prev = start = None
            continue
        if not prev or not 0 < t - prev[0] <= 25 or prev[1] - pct not in (0, 1):
            start = None
        elif start is None:
            if pct < prev[1]:
                start = pct
                area = 0
        else:
            area -= (prev[2] + ua) * (t - prev[0]) / 2
            drop = start - pct
            if drop >= 20 and pct < prev[1] and (not best or drop > best[0]):
                best = drop, area / 3600000
        prev = t, pct, ua
    return best


def capacity_report(result):
    drop, used = result
    equivalent = used * 100 / drop
    summary = f"Израсходовано {used:.0f} мА·ч за {drop} п. п. заряда."
    if not 0 < equivalent < 5000:
        return summary + " Пересчёт вне диапазона оценки износа."
    return (summary + f" По шкале Android это около {equivalent:.0f} мА·ч за полный цикл. "
            f"Разница с номиналом около {100 - equivalent / 50:.0f} %. "
            "Оценка зависит от калибровки индикатора заряда.")


def resume_trial():
    """Local one-shot. No ADB data is passed to the CLI."""
    config = STATE / "trial-resume.txt"
    if not config.is_file():
        return
    import uuid
    thread, exe = config.read_text(encoding="utf-8-sig").splitlines()
    thread = str(uuid.UUID(thread))
    path = Path(exe).resolve(strict=True)
    if path.name.lower() != "codex.exe" or not path.is_relative_to(Path(os.environ["ProgramFiles"]) / "WindowsApps"):
        raise ValueError("Invalid Codex executable")
    try:
        lock = (STATE / "trial-resumed.lock").open("x", encoding="ascii")
    except FileExistsError:
        return
    with lock, (STATE / "trial-resume.log").open("ab") as log:
        command = [str(path), "exec", "resume", "--skip-git-repo-check",
                   "-o", str(STATE / "trial-result.txt"), thread,
                   "Сработал локальный обработчик замера Redmi. Проверь живое состояние телефона, "
                   "архив и последние указания пользователя в этом чате. Сверь расход по току и CAR, "
                   "проверь ACC и USB. Перед любыми изменениями загрузки обязателен независимый "
                   "критик по просьбе пользователя. Не повторяй прошивку. Сам сигнал не подтверждает "
                   "успешный тест или разрешение на прошивку. Не жди в фоне. Сообщи результат."]
        process = subprocess.Popen(command, cwd=Path(__file__).resolve().parents[2],
                                   stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                                   creationflags=subprocess.CREATE_NO_WINDOW)
        lock.write(f"{time.ctime()} PID {process.pid}\n")


def trial_event(values, idle, level):
    """Archive this trial once when its completion marker appears."""
    watch = STATE / "trial.watch"
    if not watch.exists():
        return
    phase = values.get("TRIAL", "unknown")
    if phase == "finished":
        folder = STATE / "trial-20261216"
        folder.mkdir(exist_ok=True)
        if not (folder / "archived").exists():
            for name in ("trial", "trial.log", "gauge.log"):
                raw = subprocess.check_output(
                    ADB + ["exec-out", f"su -c 'cd /data/adb/jarvis-wear && cat {name}'"],
                    timeout=12, stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW)
                if not raw or len(raw) > 2000000:
                    return
                (folder / name).write_bytes(raw)
            (folder / "archived").touch()
        if idle and level == 50:
            phase = "usb_idle"
        elif time.time() - (folder / "archived").stat().st_mtime > 4 * 3600:
            phase = "charge_timeout"
    state = STATE / "trial-status.txt"
    old = state.read_text(encoding="ascii").splitlines()[0] if state.exists() else ""
    if phase != old:
        state.write_text(f"{phase}\n{time.ctime()}\n", encoding="ascii")
    if phase in ("usb_idle", "charge_timeout"):
        resume_trial()
        watch.unlink(missing_ok=True)


def wear_sample():
    raw = subprocess.check_output(
        ADB + ["shell", "su -c 'cat /sys/class/power_supply/battery/uevent; "
               "echo ONLINE=$(cat /sys/class/power_supply/charger/online); "
               "cd /data/adb/jarvis-wear || exit 1; "
               "if test -f running; then echo TRIAL=running; "
               "elif grep -q ^End trial.log 2>/dev/null; then echo TRIAL=finished; fi; "
               "echo SAMPLES; "
               "if test -s last; then stat -c %Y last; cat last; fi'"],
        timeout=10, stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW,
    ).decode("ascii").replace("\r", "")
    header, _, data = raw.partition("SAMPLES\n")
    values = dict(s.split("=", 1) for s in header.splitlines() if "=" in s)
    def number(key):
        return int(values.get("POWER_SUPPLY_" + key, ""))
    if number("CHARGE_FULL_DESIGN") != 5000:
        return
    ma = number("CURRENT_NOW") / 1000
    idle = values.get("ONLINE") == "1" and number("CHARGING_ENABLED") == 0 and abs(ma) <= 40
    saved = STATE / "capacity.txt"
    if data:
        stamp, _, samples = data.partition("\n")
        result = estimate_capacity(samples)
        if result:
            date = time.strftime("%Y-%m-%d %H:%M", time.localtime(int(stamp)))
            saved.write_text(f"{date}. {capacity_report(result)}", encoding="utf-8")
    estimate = saved.read_text(encoding="utf-8") if saved.exists() else "Для оценки износа пока мало данных."
    now = time.strftime("%Y-%m-%d %H:%M:%S")
    cycles = number("CYCLE_COUNT")
    with (STATE / time.strftime("wear-%Y-%m.csv")).open("a", encoding="ascii") as f:
        if not f.tell():
            f.write("local_time,cycles,current_ma,idle,level,temp_c,full_uah\n")
        f.write(f"{now},{cycles},{ma},{int(idle)},{number('CAPACITY')},{number('TEMP')/10},{number('CHARGE_FULL')}\n")
    mode = "Питание от USB, ток батареи близок к нулю" if idle else "Питание в обход батареи не подтверждено"
    (STATE / "battery.txt").write_text(
        f"{now}\n{mode}.\nЗаряд {number('CAPACITY')} %, ток {ma} мА, температура {number('TEMP')/10} °C.\n"
        f"Счётчик циклов {cycles}. Номинал 5000 мА·ч.\n{estimate}\n", encoding="utf-8")
    trial_event(values, idle, number("CAPACITY"))


def battery_sample():
    # Read-only, every five minutes. No account data or application logs.
    output = subprocess.check_output(
        ADB + ["shell", "dumpsys battery"], timeout=6,
        stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW,
    ).decode("utf-8", "replace")
    values = dict(line.strip().split(": ", 1) for line in output.splitlines() if ": " in line)
    if "temperature" not in values or "level" not in values:
        return
    log = STATE / time.strftime("battery-%Y-%m.csv")
    with log.open("a", encoding="ascii") as f:
        if not f.tell():
            f.write("local_time,charge_pct,temp_c,voltage_mv,status,usb\n")
        level, temp, voltage, status = (int(values.get(k, "-1")) for k in
                                        ("level", "temperature", "voltage", "status"))
        usb = int(values.get("USB powered") == "true")
        f.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')},{level},{temp / 10:.1f},{voltage},{status},{usb}\n")


def allowed(reply, recent, now):
    parts = reply.split()
    if len(parts) != 2 or parts[1] not in APPS:
        return None
    timestamp = recent.pop(parts[0], None)
    if timestamp is not None and 0 <= now - timestamp < 25:
        return APPS[parts[1]]
    return None


def recover_usb():
    # Windows sometimes retains the Redmi USB interface after ADB drops its transport.
    # Leave an unplugged phone, pending authorization and other ADB devices alone.
    handle = c.c_uint32()
    if c.windll.cfgmgr32.CM_Locate_DevNodeW(c.byref(handle), USB_ID, 0) != 0:
        return
    def adb(command):
        return subprocess.check_output(
            [ADB[0], command], stderr=subprocess.DEVNULL, timeout=10,
            creationflags=subprocess.CREATE_NO_WINDOW,
        ).decode("utf-8", "replace")
    if adb("devices").strip() != "List of devices attached":
        return
    server = adb("server-status")
    if os.path.basename(ADB[0]) not in server or "executable_absolute_path:" not in server:
        return
    path = server.split("executable_absolute_path:", 1)[1].splitlines()[0].strip().strip('"')
    if Path(path) != Path(ADB[0]):
        return
    adb("kill-server")
    adb("start-server")


def sample_power():
    # A slow USB sensor must never delay camera heartbeats.
    try:
        battery_sample()
        wear_sample()
    except (ValueError, OSError, subprocess.SubprocessError):
        pass


def update_legacy_camera(camera, webcam, reply, enabled):
    # The paired USB profile already supplies the physical camera and mic.
    # A second DirectShow filter has the same label but no frame producer.
    if enabled:
        camera.connect()
    if reply.startswith("CAM "):
        request, _, reply = reply.partition("\n")
        if enabled:
            webcam.request(request.strip())
    return reply


def main():
    once = "--once" in sys.argv
    STATE.mkdir(exist_ok=True)
    stop = STATE / "stop"
    if not once:
        KERNEL.CreateMutexW.restype = c.c_void_p
        mutex = KERNEL.CreateMutexW(None, False, "Local\\LindaDeskLink")
        if not mutex or KERNEL.GetLastError() == 183:
            return
        stop.unlink(missing_ok=True)
    last_idle, last_total = cpu_times()
    time.sleep(0.5)
    recent = {}
    last_launch = -100.
    next_sample = 0.
    failures = 0
    next_recovery = 0.
    camera = Camera(STATE)
    webcam = Receiver(ADB, STATE, camera)
    proof = UsbProof() if not once and (STATE / "jarvis-usb.pub").is_file() else None
    playback = None
    if proof:
        try:
            import wake_playback
            playback = wake_playback.start(ADB, present_usb, STATE, proof.playback_allowed)
        except (ImportError, OSError, RuntimeError):
            pass  # The camera, microphone and clock can run without a render reference.
    if not once:
        camera.cleanup_stale()
    quota = ClockQuota()
    if not once:
        threading.Thread(target=quota.refresh, daemon=True).start()
    while not stop.exists() or once:
        idle, total = cpu_times()
        cpu = round(100 * (1 - (idle - last_idle) / max(1, total - last_total)))
        last_idle, last_total = idle, total
        token = secrets.token_hex(8)
        gpu_load, gpu_temp, vram = gpu()
        status = (f"{int(time.time())} {min(100, max(0, cpu))} {gpu_load} {memory()} "
                  f"{cpu_temperature()} {gpu_temp} {legion_mode()} {quota.fields(time.time())} "
                  f"{vram} {disk_c()} {token}")
        try:
            demand = "-" if proof else camera.request()
            reply = exchange(status, demand)
            if proof:
                try:
                    proof.respond()
                except (ValueError, OSError, subprocess.SubprocessError):
                    pass
            reply = update_legacy_camera(camera, webcam, reply, not once and proof is None)
            now = time.monotonic()
            app = allowed(reply, recent, now)
            recent = {k: v for k, v in recent.items() if now - v < 25}
            recent[token] = now
            if once:
                print(status.rsplit(" ", 1)[0])
                return
            if app and now - last_launch >= 15:
                subprocess.Popen([str(app)], cwd=SYSTEM)
                last_launch = now
            if now >= next_sample:
                next_sample = now + 300
                threading.Thread(target=sample_power, daemon=True).start()
            result = "connected"
            failures = 0
        except (OSError, UnicodeError, subprocess.SubprocessError):
            if once:
                raise
            camera.disconnect()
            recent.clear()
            result = "offline"
            failures += 1
            if failures >= 2 and time.monotonic() >= next_recovery:
                next_recovery = time.monotonic() + 300
                try:
                    recover_usb()
                except (OSError, subprocess.SubprocessError):
                    pass
        (STATE / "status.txt").write_text(f"{time.ctime()} {result}\n")
        delay = 1 if demand != "-" else 5
        camera.wake.wait(delay if result == "connected" else 3)
        camera.wake.clear()
    quota.stop.set()
    if playback:
        playback.set()
    camera.disconnect()
    if webcam.worker:
        webcam.worker.join(timeout=20)


if __name__ == "__main__":
    main()
