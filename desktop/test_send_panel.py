import unittest
import tempfile
from unittest.mock import patch
from pathlib import Path
from io import BytesIO

from PIL import Image
import send_panel as panel


class PanelTests(unittest.TestCase):
    def test_sizes_and_animation(self):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory)/"кадр ПК.png"
            Image.new("RGB", (2560, 1440)).save(file)
            data = panel.prepare(file)
            with Image.open(BytesIO(data)) as result:
                self.assertEqual(result.size, (1600, 900))
            a, b = [Image.new("RGB", (80, 60), c) for c in ("blue", "green")]
            gif = file.with_suffix(".gif")
            a.save(gif, save_all=True, append_images=[b], duration=200)
            self.assertEqual(panel.prepare(gif), gif.read_bytes())

    def test_pin_target_and_frame(self):
        with patch.object(panel, "prepare", return_value=b"\x1a\r\n\x00"), patch.object(
                Path, "read_text", return_value="redmi"), patch.object(panel, "run") as run:
            run.side_effect = [b"wrong", b"redmi\n", b"813\n 813 815 LindaPanel\n", b""]
            panel.send(Path("not a command"))
            cmd, frame = run.call_args.args
            self.assertEqual(cmd[2], panel.WIFI)
            self.assertEqual(cmd[-1], panel.SINK)
            self.assertEqual(panel.base64.b64decode(frame, validate=True), b"LPN1\0\0\0\4\x1a\r\n\x00")

    def test_stale_fifo_without_reader(self):
        with patch.object(panel, "prepare", return_value=b"test"), patch.object(
                Path, "read_text", return_value="redmi"), patch.object(panel, "run") as run:
            for listing in (b"", b"813\n", b"813\n 814 815 LindaPanel\n"):
                run.side_effect = [b"redmi", listing]
                with self.assertRaisesRegex(ValueError, "Откройте"):
                    panel.send(Path("x"))
            self.assertTrue(all(len(call.args) == 1 for call in run.call_args_list))

    def test_unknown_phone_is_not_sent_data(self):
        with patch.object(panel, "prepare", return_value=b"test"), patch.object(
                Path, "read_text", return_value="redmi"), patch.object(panel, "run", return_value=b"other") as run:
            with self.assertRaises(ValueError):
                panel.send(Path("x"))
            self.assertEqual(run.call_count, 2)
            self.assertTrue(all(len(call.args) == 1 for call in run.call_args_list))
