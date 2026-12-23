import base64
import io
import struct
import unittest
from unittest.mock import MagicMock, Mock, patch
import numpy as np
import wake_playback as wake


class PlaybackTest(unittest.TestCase):
    def test_silence_and_tone(self):
        self.assertEqual(bytes(60), wake.powers(np, bytes(4800*4), 48000, 2))
        tone = np.sin(np.arange(4800)*2*np.pi*1100/48000)*9000
        data = np.repeat(tone.astype("<i2"), 2).tobytes()
        levels = wake.powers(np, data, 48000, 2)
        self.assertEqual(3, np.argmax(list(levels[:12])))

    def test_muted_render_and_windows_eof(self):
        pipe = Mock(stdin=io.BytesIO())
        pipe.poll.return_value = None
        pa = MagicMock()
        audio = pa.PyAudio.return_value.__enter__.return_value
        audio.get_default_wasapi_loopback.return_value = dict(isLoopbackDevice=True,
            defaultSampleRate=48000, maxInputChannels=2, index=2)
        audio.open.return_value.get_read_available.return_value = 4800
        stop = Mock()
        stop.is_set.return_value = False
        with patch.object(wake, "render_state", return_value=("speaker", True)), \
             patch.object(wake, "powers", return_value=bytes([26])*60):
            wake.pump(pipe, stop, pa, np, lambda: len(pipe.stdin.getvalue()) < 93*28)
        raw = pipe.stdin.getvalue()
        self.assertNotIn(bytes([26]), raw)
        self.assertEqual(struct.pack("<4sI", b"LPR1", 26) + bytes(60),
                         base64.b64decode(raw.splitlines()[26], validate=True))

    def test_never_open_capture_device(self):
        pa = MagicMock()
        audio = pa.PyAudio.return_value.__enter__.return_value
        audio.get_default_wasapi_loopback.return_value = {"isLoopbackDevice": False}
        with patch.object(wake, "render_state", return_value=("speaker", False)):
            self.assertRaises(ValueError, wake.pump, None, None, pa, np, lambda: True)
        audio.open.assert_not_called()
