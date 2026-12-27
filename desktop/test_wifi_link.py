import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch
with patch.object(Path, "read_text", return_value="TESTREDMI"):
    import wifi_link as wifi


class WifiLinkTest(unittest.TestCase):
    def test_bridge_pin_requires_usb_and_never_overwrites(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(wifi, "HOME", Path(tmp)):
            with patch.object(wifi.desk, "local_adb", return_value="different") as adb:
                with self.assertRaises(ValueError):
                    wifi.pin_bridge()
                self.assertEqual(adb.call_count, 1)
            wifi.identity(Path(tmp))
            encoded = wifi.base64.b64encode((Path(tmp) / "client.der").read_bytes()).decode()
            with patch.object(wifi.desk, "local_adb", side_effect=[wifi.desk.serial, encoded] * 2):
                wifi.pin_bridge()
                pin = Path(tmp) / "bridge.der"
                self.assertEqual(pin.read_bytes(), (Path(tmp) / "client.der").read_bytes())
                pin.write_bytes(b"previous")
                with self.assertRaises(ValueError):
                    wifi.pin_bridge()
                self.assertEqual(pin.read_bytes(), b"previous")

    def test_wall_power_is_separate_from_usb_data(self):
        for ac, usb, expected in [("false", "true", "USB"), ("true", "false", "AC")]:
            battery = f" AC powered: {ac}\n USB powered: {usb}\n"
            self.assertEqual(expected, wifi.power_source(battery, "  configured=false\n"))
            for state in ("configured=true", "unknown"):
                with self.assertRaises(ValueError):
                    wifi.power_source(battery, state)

    def test_wireless_verification(self):
        def fake(*args):
            if args == ("devices",):
                return "List of devices attached\n127.0.0.1:37562 device\n"
            self.assertEqual(args[:4], ("-s", wifi.TARGET, "shell", "-T"))
            return {"getprop ro.serialno": wifi.desk.serial, "getprop ro.adb.secure": "1",
                    "ip route get " + wifi.PC: "dev wlan0 src " + wifi.PHONE[0],
                    "dumpsys battery": "AC powered: false\nUSB powered: false\n",
                    "dumpsys usb | head -n 25": "configured=false",
                    "cat /proc/sys/kernel/random/boot_id": "afd818dd-ca60-4af6-b895-13d814f130cb",
                    "getprop sys.boot_completed": "1"}.get(args[-1], args[-1].removeprefix("echo "))
        with patch.object(wifi, "wired", return_value=False), patch.object(wifi.desk, "local_adb", side_effect=fake), patch("builtins.print"):
            wifi.verify_unplugged()
        with patch.object(wifi, "wired", return_value=True), self.assertRaises(ValueError):
            wifi.verify_unplugged()
        with patch.object(wifi, "wired", return_value=False), patch.object(wifi.desk, "local_adb",
                return_value=wifi.desk.serial + " device"), self.assertRaises(ValueError):
            wifi.verify_unplugged()

    def test_priority(self):
        with patch.object(wifi.desk, "present_usb", return_value=True), self.assertRaises(ValueError):
            wifi.session(probe=True)
        for usb, linda, expected in [(False, False, False), (True, False, True), (False, True, True)]:
            with patch.object(wifi.desk, "present_usb", side_effect=[usb, linda]):
                self.assertEqual(expected, wifi.wired())

    def test_display_rejects_non_numeric(self):
        with patch.object(wifi.desk, "gpu", return_value=("-", "-", "-")), \
                patch.object(wifi.desk, "disk_c", return_value="23 5; bad"):
            with self.assertRaises(ValueError):
                wifi.status((0, 0), wifi.desk.ClockQuota())

    @unittest.skipUnless(os.getenv("LINDA_TLS_CP"), "build Kotlin classes and set LINDA_TLS_CP")
    def test_actual_linda_tls(self):
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization as fmt
        from cryptography.hazmat.primitives.serialization import pkcs12
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            other = base / "other"
            other.mkdir()
            server = base / "server"
            server.mkdir()
            for place in (base, server, other):
                wifi.identity(place)
            der = (server / "client.der").read_bytes()
            key = fmt.load_pem_private_key((server / "client.pem").read_bytes(), None)
            (base / "mock.p12").write_bytes(pkcs12.serialize_key_and_certificates(
                b"LindaWifi2", key, x509.load_der_x509_certificate(der), None,
                fmt.BestAvailableEncryption(b"loopback")))
            (other / "server.der").write_bytes(der)
            (base / "server.der").write_bytes((other / "client.der").read_bytes())
            cmd = [str(Path(os.environ["JAVA_HOME"]) / "bin/java.exe"), "-cp", os.environ["LINDA_TLS_CP"],
                   str(Path(__file__).with_name("WifiLoopback.java")), tmp]
            with subprocess.Popen(cmd, stdout=subprocess.PIPE) as java:
                try:
                    address = ("127.0.0.1", int(java.stdout.readline()))
                    for bad in (other, base):
                        with socket.create_connection(address, 5) as conn, self.assertRaises((OSError, ValueError)):
                            wifi.authenticate(conn, bad)
                    (base / "server.der").write_bytes(der)
                    with socket.create_connection(address, 5) as conn, wifi.authenticate(conn, base) as tls:
                        left, right = socket.socketpair()
                        done = threading.Event()
                        task = threading.Thread(target=wifi.pump, args=(right, tls, done), daemon=True)
                        task.start()
                        with left:
                            left.settimeout(8)
                            payload = bytes(range(256)) * 300
                            left.sendall(payload)
                            echo = bytearray()
                            while len(echo) < len(payload):
                                part = left.recv(8192)
                                self.assertTrue(part)
                                echo.extend(part)
                            self.assertEqual(echo, payload)
                        task.join(3)
                        self.assertTrue(done.is_set())
                    self.assertEqual(java.wait(5), 0)
                finally:
                    if java.poll() is None:
                        java.kill()
