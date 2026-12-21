import unittest
import tempfile
from pathlib import Path
from unittest.mock import Mock, patch
with patch.object(Path, "read_text", return_value="TESTREDMI"):
    import desk_link as link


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
        if 'printf' in command:
            self.commands.append(command)
            return ''
        return self.message

    def feed(self, phase='stock', transport='1', suffix=''):
        self.transport = transport
        self.message = 'LindaUSB1.'+phase+'.'+self.session+'.'+'a'*32+suffix
        self.pnp.side_effect = lambda profile: (phase=='stock') == (profile=='adb')
        self.state.respond()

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
