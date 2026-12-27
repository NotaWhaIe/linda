"""Linda personal Wi-Fi transport. USB provisioning, mutual TLS, display-only W3."""
import argparse
import base64
import hashlib
from datetime import datetime, timedelta, timezone
from pathlib import Path
import os
import re
import secrets
import select
import socket
import ssl
import struct
import subprocess
import threading
import time
import desk_link as desk

HOME = Path(os.environ["LOCALAPPDATA"]) / "LindaWifi"
PHONE = ("192.168.0.26", 37564)
PC = "192.168.0.13"
LOCAL = ("127.0.0.1", 37562)
TARGET = "%s:%d" % LOCAL
PACKAGE = "com.skycatslab.lindaai"
ERRORS = (OSError, ValueError, subprocess.SubprocessError)


def identity(base):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization as fmt
    from cryptography.hazmat.primitives.asymmetric import ec
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Linda workstation")])
    now = datetime.now(timezone.utc)
    key = ec.generate_private_key(ec.SECP256R1())
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(days=1)).not_valid_after(now + timedelta(days=1825))
            .sign(key, hashes.SHA256()))
    with (base / "client.pem").open("xb") as f:
        f.write(key.private_bytes(fmt.Encoding.PEM, fmt.PrivateFormat.PKCS8, fmt.NoEncryption()))
        f.write(cert.public_bytes(fmt.Encoding.PEM))
    (base / "client.der").write_bytes(cert.public_bytes(fmt.Encoding.DER))


def usb(script, data=None):
    if desk.local_adb("-d", "get-serialno").strip() != desk.serial:
        raise ValueError("Check USB serial")
    return subprocess.check_output(
        [desk.ADB[0], "-H", "127.0.0.1", "-P", "5037", "-d", "shell", "-T",
         f'test "$(getprop ro.serialno)" = {desk.serial} && '
         f"run-as {PACKAGE} sh -c 'mkdir -p no_backup && cd no_backup && {script}'"],
        input=data, timeout=12, creationflags=subprocess.CREATE_NO_WINDOW)


def enroll():
    # Only public DER crosses USB. Never enroll from network data.
    HOME.mkdir(exist_ok=True)
    if HOME.is_symlink() or HOME.is_junction():
        raise ValueError("Unsafe pairing directory")
    sid = subprocess.check_output(["whoami.exe", "/user", "/fo", "csv", "/nh"])
    sid = re.search(rb"S-1-[\d-]+", sid).group().decode("ascii")
    subprocess.run(["icacls.exe", str(HOME), "/inheritance:r", "/grant:r",
                    f"*{sid}:(OI)(CI)F"], check=True, stdout=subprocess.DEVNULL)
    if not (HOME / "client.pem").exists():
        identity(HOME)
    data = (HOME / "client.der").read_bytes()
    # Windows adb shell may treat 0x1a as EOF and translate LF on binary input/output.
    encoded = base64.b64encode(data).decode("ascii")
    digest = hashlib.sha256(data).hexdigest()
    check = usb(f"umask 077; echo {encoded} | base64 -d > wifi.new && "
                f'test "$(sha256sum wifi.new | cut -d " " -f1)" = {digest} && '
                "if test -f wifi-client.der; then cmp wifi-client.der wifi.new && rm wifi.new; "
                "else mv wifi.new wifi-client.der; fi && base64 wifi-client.der")
    if base64.b64decode(b"".join(check.split()), validate=True) != data:
        raise ValueError("USB certificate mismatch")


def pin():
    der = base64.b64decode(b"".join(usb("base64 wifi-server.der").split()), validate=True)
    from cryptography import x509
    x509.load_der_x509_certificate(der)
    path = HOME / "server.der"
    if path.exists() and path.read_bytes() != der:
        raise ValueError("Phone key changed. Recheck over USB")
    if not path.exists():
        with path.open("xb") as file:
            file.write(der)


def pin_bridge():
    """Read only the public certificate over a trusted wired ADB connection."""
    if desk.local_adb("-d", "get-serialno").strip() != desk.serial:
        raise ValueError("Check USB serial")
    data = desk.local_adb("-d", "shell", "-T",
        "su -c 'base64 /data/user_de/0/com.skycatslab.bridge/no_backup/wifi-server.der'")
    der = base64.b64decode("".join(data.split()), validate=True)
    ssl.create_default_context().load_verify_locations(cadata=der)
    path = HOME / "bridge.der"
    if path.exists():
        if path.read_bytes() != der:
            raise ValueError("Bridge identity changed")
        return
    with path.open("xb") as stream:
        stream.write(der)


def authenticate(sock, base, protocol=b"LAD1", *, certificate="server.der"):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False  # no DNS, exact device certificate paired via USB
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    expected = (base / certificate).read_bytes()
    ctx.load_verify_locations(cadata=expected)
    ctx.verify_flags |= ssl.VERIFY_X509_PARTIAL_CHAIN
    ctx.load_cert_chain(base / "client.pem")
    tls = ctx.wrap_socket(sock)
    try:
        if not secrets.compare_digest(expected, tls.getpeercert(binary_form=True)):
            raise ValueError("Wrong Redmi certificate")
        tls.sendall(protocol)
        if tls.recv(1) != b"\x01":
            raise ValueError("ADB guard not ready")
        return tls
    except Exception:
        tls.close()
        raise


def pump(local, tls, done):
    try:
        with local:
            local.settimeout(10)
            heartbeat = time.monotonic() + 5
            while not done.is_set():
                ready = [tls] if tls.pending() else select.select([local, tls], [], [], 1)[0]
                if tls in ready:
                    block = tls.recv(32768)
                    if not block:
                        break
                    local.sendall(block)
                if local in ready:
                    block = local.recv(32768)
                    if not block:
                        break
                    tls.sendall(struct.pack(">H", len(block)) + block)
                if time.monotonic() >= heartbeat:
                    tls.sendall(b"\0\0")
                    heartbeat = time.monotonic() + 5
    except OSError:
        pass
    finally:
        done.set()


def status(previous, quota):
    idle, total = desk.cpu_times()
    cpu = round(100 * (1 - (idle - previous[0]) / max(1, total - previous[1])))
    gpu, temp, vram = desk.gpu()
    now = int(time.time())
    line = (f"{now} {min(100,max(0,cpu))} {gpu} {desk.memory()} "
            f"{desk.cpu_temperature()} {temp} {desk.legion_mode()} {quota.fields(now)} "
            f"{vram} {desk.disk_c()} {secrets.token_hex(8)}")
    if len(line) > 128 or not re.fullmatch(r"(?:[0-9-]+ ){14}[a-f0-9]{16}", line):
        raise ValueError("Invalid local display fields")
    return (idle, total), line


def wired():
    return desk.present_usb("adb") or desk.present_usb("linda,adb")


def power_source(battery, usb):
    # Charger type (USB vs AC) is independent of USB data enumeration.
    if "UPDATES STOPPED" in battery.upper():
        raise ValueError("Battery readings suspended")
    values = dict(re.findall(r"^\s*(AC|USB) powered: (true|false)\s*$", battery, re.M))
    state = re.search(r"^\s*configured=(true|false)\s*$", usb, re.M)
    if len(values) != 2 or not state or state[1] != "false":
        raise ValueError("USB data active or unknown power state")
    return "+".join(k for k in ("AC", "USB") if values[k] == "true") or "battery"


def verify_unplugged(wall=False):
    if wired():
        raise ValueError("Disconnect the USB cable first")
    if any(row.split()[:1] == [desk.serial] for row in desk.local_adb("devices").splitlines()):
        raise ValueError("USB transport still present")
    def read(command):
        return desk.local_adb("-s", TARGET, "shell", "-T", command).strip()
    if read("getprop ro.serialno") != desk.serial or read("getprop ro.adb.secure") != "1":
        raise ValueError("Unexpected device or ADB settings")
    route = read(f"ip route get {PC}")
    if "dev wlan0" not in route or PHONE[0] not in route:
        raise ValueError("Unexpected route")
    power = power_source(read("dumpsys battery"), read("dumpsys usb | head -n 25"))
    if wall != (power != "battery"):
        raise ValueError("Unexpected power source: " + power)
    boot = read("cat /proc/sys/kernel/random/boot_id")
    if not re.fullmatch(r"[a-f0-9-]{36}", boot) or read("getprop sys.boot_completed") != "1":
        raise ValueError("Boot not complete")
    challenge = secrets.token_hex(16)
    if read("echo " + challenge) != challenge or wired():
        raise ValueError("No wireless command response")
    print("Verified wireless shell", TARGET, "power", power, "boot_id", boot)


def session(probe=False):
    if desk.present_usb("linda,adb"):
        raise ValueError("Do not restart adbd while the USB media profile is attached")
    with socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        listener.bind(LOCAL)
        with socket.create_connection(PHONE, 4, (PC, 0)) as raw:
            raw.settimeout(15)
            with authenticate(raw, HOME, certificate="bridge.der") as tls:
                listener.listen(1)
                listener.settimeout(6)
                done = threading.Event()
                quota = desk.ClockQuota()
                def accept():
                    try:
                        local, _ = listener.accept()
                        pump(local, tls, done)
                    except OSError:
                        done.set()
                thread = threading.Thread(target=accept, daemon=True)
                thread.start()
                try:
                    desk.local_adb("connect", TARGET)
                    def shell(script):
                        return desk.local_adb("-s", TARGET, "shell", "-T", script).strip()
                    if shell("getprop ro.serialno") != desk.serial:
                        raise ValueError("Unexpected device")
                    print("Verified", TARGET, shell("cat /proc/sys/kernel/random/boot_id"), flush=True)
                    if probe:
                        return
                    threading.Thread(target=quota.refresh, daemon=True).start()
                    previous = desk.cpu_times()
                    while not done.wait(5) and not wired() and not (HOME / "stop").exists():
                        previous, line = status(previous, quota)
                        try:
                            shell(f"run-as {PACKAGE} sh -c 'cd cache && test -p desk.pipe && "
                                  f'toybox timeout 1 sh -c "echo W3 {line} >desk.pipe"\'')
                        except ERRORS:
                            # A missing FIFO should not cause an adbd restart.
                            if shell("getprop ro.serialno") != desk.serial:
                                raise
                finally:
                    quota.stop.set()
                    done.set()
                    try:
                        desk.local_adb("disconnect", TARGET)
                    except ERRORS:
                        pass
                    thread.join(2)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["enroll", "pin", "pin-bridge", "probe", "run", "verify", "verify-wall", "disable"])
    action = parser.parse_args().action
    if action == "enroll":
        return enroll()
    if action == "pin":
        return pin()
    if action == "pin-bridge":
        return pin_bridge()
    if action == "disable":
        (HOME / "stop").touch()
        return usb("rm -f wifi-client.der")
    if action == "probe":
        return session(probe=True)
    if action in ("verify", "verify-wall"):
        return verify_unplugged(action == "verify-wall")
    if not (HOME / "bridge.der").is_file():
        raise ValueError("USB pairing required")
    desk.KERNEL.CreateMutexW.restype = desk.c.c_void_p
    mutex = desk.KERNEL.CreateMutexW(None, False, "Local\\LindaWifiLink")
    if not mutex or desk.KERNEL.GetLastError() == 183:
        return
    detached = None
    while not (HOME / "stop").exists():
        try:
            # Give the USB guardian time to finish restoring the stock profile.
            if wired():
                detached = None
            elif detached is None:
                detached = time.monotonic()
            elif time.monotonic() - detached >= 12:
                session()
        except ERRORS as error:
            print(type(error).__name__, flush=True)
        time.sleep(8)


if __name__ == "__main__":
    main()
