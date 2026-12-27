from pathlib import Path
import unittest
from unittest.mock import patch
import io
import time
import numpy as np
from PIL import Image
with patch.object(Path, "read_text", return_value="TESTREDMI"):
    import wifi_media as media


class WifiMediaTest(unittest.TestCase):
    def test_microphone_without_video(self):
        demand = media.MicDemand()
        demand.tick(1)
        self.assertFalse(demand.active(1.05))
        demand.tick(1.02)
        demand.tick(1.04)
        self.assertTrue(demand.active(1.15))
        self.assertFalse(demand.active(1.35))

    def test_camera_nv12(self):
        jpeg = io.BytesIO()
        Image.new("RGB", (640, 480), "white").save(jpeg, format="JPEG")
        data = media.decode_jpeg(jpeg.getvalue(), 0)
        self.assertEqual(len(media.BLACK), data.nbytes)
        self.assertEqual(235, data[0])
        self.assertIn(data[-1], [128, 129])
        portrait = media.decode_jpeg(jpeg.getvalue(), 90)
        self.assertEqual(16, portrait[0])
        self.assertEqual(235, portrait[480])
        with self.assertRaises(ValueError):
            media.decode_jpeg(jpeg.getvalue(), 20)

    def test_render_only_current_packets(self):
        cable = media.Cable()
        mem = bytearray(3840)
        cable.available = cable.active = True
        cable.packets.put((time.monotonic()-1, bytes([2])*1920))
        cable.render(mem, 960, None, None)
        self.assertFalse(any(mem))
        mono = np.arange(960, dtype=np.int16)
        cable.offer(mono.tobytes())
        cable.render(mem, 960, None, None)
        self.assertTrue(np.array_equal(np.repeat(mono, 2), np.frombuffer(mem, dtype=np.int16)))
        cable.available = False
        cable.render(mem, 960, None, None)
        self.assertFalse(any(mem))

    def test_no_default_output_fallback(self):
        class Endpoints:
            def query_devices(self):
                return [{"name": "Speakers", "hostapi": 0}]
            def query_hostapis(self, i):
                return {"name": "Windows WASAPI"}
        with self.assertRaises(OSError):
            media.wasapi_devices(Endpoints())
