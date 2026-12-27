import unittest
import tempfile
from pathlib import Path
from unittest.mock import Mock, patch
with patch.object(Path, "read_text", return_value="TESTREDMI"):
    import desk_link as link


class RamStatus(unittest.TestCase):
    def test_free_space_and_percent_used(self):
        gib = 1 << 30
        with patch.object(link.shutil, "disk_usage", return_value=(8*gib, 5*gib, 3*gib)) as usage:
            self.assertEqual("62 3", link.disk_c())
            usage.assert_called_once_with("C:\\")
        with patch.object(link.shutil, "disk_usage", side_effect=OSError):
            self.assertEqual("- -", link.disk_c())

    def test_vram_is_occupied_bytes_not_utilization(self):
        lib = Mock()
        lib.nvmlInit_v2.return_value = lib.nvmlDeviceGetHandleByIndex_v2.return_value = 0
        def mem(device, address):
            info = link.c.cast(address, link.c.POINTER(link.GpuMemory)).contents
            info.total, info.used = 16 << 30, 3 << 30
            return 0
        lib.nvmlDeviceGetMemoryInfo.side_effect = mem
        with patch.object(link.c, "WinDLL", return_value=lib):
            self.assertEqual(("-", "-", "19"), link.gpu())
            lib.nvmlDeviceGetMemoryInfo.side_effect = AttributeError
            self.assertEqual(("-", "-", "-"), link.gpu())
        self.assertEqual(2, lib.nvmlShutdown.call_count)

    def test_fifo_and_legacy_share_single_command_exchange(self):
        with patch.object(link.subprocess, "check_output", return_value=b"request\n") as call:
            self.assertEqual("request", link.exchange("123 4 5 6 abcdef1234567890"))
        command = call.call_args.args[0][-1]
        self.assertIn("timeout -s KILL 0.4", command)
        self.assertIn("echo D2 123 4 5 6 abcdef1234567890 >desk.pipe", command)
        self.assertEqual(1, command.count("rm -f desk.request"))
        fast, legacy = command.split("if test -p desk.pipe ")[1].split("else ")
        self.assertNotIn(".status", fast)
        self.assertIn("mv desk.new desk.status", legacy)
        self.assertIn("mv webcam.new webcam.status", legacy)


class WeeklyQuota(unittest.TestCase):
    @staticmethod
    def snapshot(used=36, reset=2000):
        return dict(limitId="codex", primary=dict(windowDurationMins=300, usedPercent=99, resetsAt=1300),
                    secondary=dict(windowDurationMins=10080, usedPercent=used, resetsAt=reset))

    def test_weekly_slot_and_legacy_response(self):
        win = self.snapshot()
        for _ in range(2):
            self.assertEqual((64, 2000), link.weekly_quota(dict(rateLimits=win), 1000))
            win["primary"], win["secondary"] = win["secondary"], win["primary"]

    def test_only_current_codex_bucket(self):
        data = dict(rateLimits=self.snapshot(0, 3000), rateLimitsByLimitId={"codex": self.snapshot()})
        self.assertEqual((64, 2000), link.weekly_quota(data, 1000))
        for bucket in ({}, {"other": self.snapshot()}, {"codex": dict(self.snapshot(), limitId="other")}):
            data["rateLimitsByLimitId"] = bucket
            self.assertIsNone(link.weekly_quota(data, 1000))

    def test_malformed_or_expired_window_cannot_show_full_allowance(self):
        for used, reset in ((101, 2000), (-1, 2000), (False, 2000), (0, 1000), (0, 999999), (0, None)):
            self.assertIsNone(link.weekly_quota(dict(rateLimits=self.snapshot(used, reset)), 1000))
        both = self.snapshot()
        both["primary"] = both["secondary"]
        self.assertIsNone(link.weekly_quota(dict(rateLimits=both), 1000))

    def test_early_reset_then_error_and_recovery_without_session_logs(self):
        clock = link.ClockQuota()
        clock.stop = Mock()
        clock.stop.is_set.side_effect = [False] * 4 + [True]
        results = []
        clock.stop.wait.side_effect = lambda _: results.append(clock.fields(1000))
        replies = [dict(rateLimits=self.snapshot()), dict(rateLimits=self.snapshot(0, 3000)),
                   OSError(), dict(rateLimits=self.snapshot(3, 3000))]
        with patch.object(link, "read_limits", side_effect=replies), patch.object(link.time, "time", return_value=1000), \
                patch.object(Path, "glob", side_effect=AssertionError("no session scan")):
            clock.refresh()
        self.assertEqual(["64 2000 - -", "100 3000 - -", "- - - -", "97 3000 - -"], results)

    def test_expiring_credits(self):
        clock = link.ClockQuota()
        self.assertEqual("- - - -", clock.fields(1000))
        clock.sample = (61, 2000), dict(availableCount=1, credits=[
            dict(status="available", resetType="codexRateLimits", expiresAt=1500)])
        self.assertEqual("61 2000 1 1500", clock.fields(1499))
        self.assertEqual("61 2000 0 -", clock.fields(1500))
        self.assertEqual("- - 0 -", clock.fields(2000))


    def test_nearest_spare(self):
        data = dict(availableCount=3, credits=[
            dict(status="available", resetType="codexRateLimits", expiresAt=t)
            for t in (2000, None, 1500)])
        self.assertEqual("3 1500", link.reset_fields(data, 1000))
        self.assertEqual("2 2000", link.reset_fields(data, 1500))
        self.assertEqual("1 -", link.reset_fields(data, 2000))


class CameraProfile(unittest.TestCase):
    def test_paired_usb_does_not_publish_virtual_camera(self):
        camera, webcam = Mock(), Mock()
        reply = link.update_legacy_camera(camera, webcam, "CAM test\nabc CALC", False)
        self.assertEqual(reply, "abc CALC")
        camera.connect.assert_not_called()
        webcam.request.assert_not_called()

    def test_legacy_camera_still_handles_requests(self):
        camera, webcam = Mock(), Mock()
        self.assertEqual(link.update_legacy_camera(camera, webcam, "CAM test\n", True), "")
        camera.connect.assert_called_once_with()
        webcam.request.assert_called_once_with("CAM test")


class Sensors(unittest.TestCase):
    def test_only_fresh_known_modes(self):
        with patch.object(link.winreg, "OpenKey") as key, patch.object(link.winreg, "QueryValueEx") as query, \
                patch.object(link.time, "time", return_value=1000):
            for value, expected in [("995 1", "1"), ("995 2", "2"), ("995 3", "3"),
                                    ("995 0", "-"), ("995 4", "-"), ("980 3", "-")]:
                query.return_value = (value, 1)
                self.assertEqual(link.legion_mode(), expected)
                query.assert_called_with(key.return_value.__enter__.return_value, "LegionMode")

    def test_cpu_temperature_freshness(self):
        with patch.object(link.winreg, "OpenKey"), patch.object(link.winreg, "QueryValueEx") as query, \
                patch.object(link.time, "time", return_value=1000):
            for value, expected in [("995 91", "91"), ("980 91", "-"), ("995 0", "-"),
                                    ("995 200", "-"), ("bad", "-"), ("1010 80", "-")]:
                query.return_value = (value, 1)
                self.assertEqual(link.cpu_temperature(), expected)
            query.side_effect = FileNotFoundError()
            self.assertEqual(link.cpu_temperature(), "-")


class Wear(unittest.TestCase):
    def samples(self, current=-1440000, step=10):
        return "\n".join(f"{i*step} {51-i//10} {current} 330" for i in range(211))

    def test_partial_discharge(self):
        self.assertEqual(link.estimate_capacity(self.samples()), (20, 800))

    def test_longer_interval_is_not_censored(self):
        data = self.samples() + "\n" + "\n".join(
            f"{i*10} {51-i//10} -6000000 330" for i in range(211, 241))
        result = link.estimate_capacity(data)
        self.assertEqual(result[0], 23)
        self.assertIn("вне диапазона", link.capacity_report(result))
        self.assertIn("20 %", link.capacity_report((20, 800)))

    def test_reject_incomplete_or_invalid(self):
        for data in (self.samples()[:-25], self.samples(100), self.samples(step=26),
                     self.samples().replace(" 330", " 420"),
                     self.samples().replace("1000 41 ", "1000 45 ")):
            self.assertIsNone(link.estimate_capacity(data))


class DeskCommands(unittest.TestCase):
    def test_one_resume_only_after_charge(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(link, "STATE", Path(temp)), \
                patch.object(link.subprocess, "Popen") as start, \
                patch.dict(link.os.environ, {"ProgramFiles":temp}):
            root = Path(temp)
            exe = root / "WindowsApps" / "codex.exe"
            exe.parent.mkdir()
            exe.touch()
            (root / "trial-resume.txt").write_text(f"00000000-0000-0000-0000-000000000001\n{exe}")
            (root / "trial.watch").touch()
            folder = root / "trial-20261216"
            folder.mkdir()
            (folder / "archived").touch()
            link.trial_event({"TRIAL":"running"}, False, 38)
            for level in (20, 45, 49, 50):
                link.trial_event({"TRIAL":"finished"}, False, level)
            start.assert_not_called()
            link.trial_event({"TRIAL":"finished"}, True, 50)
            link.resume_trial()
            start.assert_called_once()
            self.assertFalse((root / "trial.watch").exists())

    def test_strict_allowlist(self):
        for reply in ("x cmd", "x CALC extra", "NOTEPAD", "y CALC", "", "x calc"):
            self.assertIsNone(link.allowed(reply, {"x": 1}, 2))

    def test_freshness_and_replay(self):
        for action in ("CALC", "NOTEPAD"):
            tokens = {"x": 10}
            self.assertEqual(link.allowed("x " + action, tokens, 11), link.APPS[action])
            self.assertIsNone(link.allowed("x " + action, tokens, 12))
            self.assertIsNone(link.allowed("x " + action, {"x": 10}, 35))




class ProofTests(unittest.TestCase):
    def setUp(self):
        self.adb = self.mock('local_adb')
        self.pnp = self.mock('present_usb')
        self.sign = self.mock('sign_challenge')
        self.sign.return_value = 'A'*342+'=='
        self.state = link.UsbProof()
        self.session = 'b'*32
        self.serial = link.ADB[2]
        self.commands = []
        self.adb.side_effect = self.fake

    def mock(self, name):
        p = patch.object(link, name)
        self.addCleanup(p.stop)
        return p.start()

    def fake(self, *args):
        if args == ('devices','-l'):
            return self.serial+' device transport_id:'+self.transport+'\n'
        if args == ('-d','get-serialno'):
            return self.serial+'\n'
        self.assertEqual(args[:3],('-d','shell','-T'))
        command = args[3]
        self.assertIn('getprop ro.serialno', command)
        self.assertIn('getprop sys.usb.state', command)
        if 'printf' in command or 'echo R ' in command:
            self.commands.append(command)
            return ''
        return self.message

    def feed(self, phase='stock', transport='1', suffix='', ram=False):
        self.transport = transport
        self.message = 'LindaUSB1.'+phase+'.'+self.session+'.'+'a'*32+suffix
        if ram:
            self.message = 'RAM:' + self.message
        self.pnp.side_effect = lambda profile: (phase=='stock') == (profile=='adb')
        self.state.respond()

    def test_ram_uses_bound_usb_and_a_fresh_challenge(self):
        self.feed()
        self.feed('usb','1',ram=True)
        self.assertEqual(len(self.commands), 1)
        self.feed('usb','2',ram=True)
        self.assertEqual(len(self.commands), 2)
        self.assertIn('echo R ', self.commands[-1])
        self.assertNotIn('jarvis.tmp', self.commands[-1])
        self.assertIn('test -p desk.out', self.commands[-1])
        self.assertNotIn('RAM:', self.sign.call_args.args[0])

    def test_requires_matching_session_and_new_transport(self):
        self.feed('usb','2')
        self.feed(suffix=';junk')
        self.assertFalse(self.sign.called)
        self.feed()
        self.feed('usb','1')
        self.assertEqual(len(self.commands),1)
        self.feed('usb','2')
        self.assertEqual(len(self.commands),2)
        self.feed('usb','3')
        self.session = 'c'*32
        self.feed('usb','2')
        self.assertEqual(len(self.commands),2)

    def test_expired_or_tcp_and_changed_transport(self):
        with patch.object(link.time,'monotonic',side_effect=[1,47]):
            self.feed()
            self.feed('usb','2')
        self.assertEqual(len(self.commands),1)
        self.serial = '127.0.0.1:5555'
        with self.assertRaises(ValueError):
            self.feed()
        with patch.object(link,'usb_transport',side_effect=['2','3']):
            self.feed()
        self.assertEqual(len(self.commands),1)

    def test_ambiguous_pnp_and_no_usb(self):
        for state in (True,False):
            self.pnp.return_value = state
            self.state.respond()
        self.adb.assert_not_called()


if __name__ == "__main__":
    unittest.main()
