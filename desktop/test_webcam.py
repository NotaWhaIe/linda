import socket
import unittest
from unittest.mock import patch
import numpy as np
from webcam import Receiver, convert, receive, WIDTH, HEIGHT


class WebcamTests(unittest.TestCase):
    def test_nv21_chroma_and_orientation(self):
        y = np.arange(WIDTH * HEIGHT, dtype=np.uint8)
        vu = np.tile(np.array([130, 120], np.uint8), y.size // 4)
        buf = np.concatenate((y, vu))
        for angle in (0, 180):
            out = convert(buf, WIDTH, HEIGHT, angle)
            np.testing.assert_array_equal(out[:y.size], y if angle == 0 else y[::-1])
            self.assertEqual(list(out[y.size:y.size+2]), [120, 130])

    def test_portrait_has_borders(self):
        frame = bytes([50, 60, 70, 80, 140, 120])
        out = convert(frame, 2, 2, 90)
        self.assertEqual(list(out[[0, 120, 839, 959]]), [16, 70, 50, 16])

    def test_incomplete_frame(self):
        first, second = socket.socketpair()
        with first, second:
            first.sendall(b'123')
            first.shutdown(socket.SHUT_WR)
            with self.assertRaises(EOFError):
                receive(second, 4)

    @patch('webcam.threading.Thread')
    def test_validate_one_time_request(self, worker):
        receiver = Receiver([], None)
        for arg in ['CAM 0 ', 'CAM 65536 ', 'CAM 90; ', 'BAD 80 ']:
            receiver.request(arg + 'a' * 32)
        worker.assert_not_called()
        for _ in range(2):
            receiver.request('CAM 54000 ' + 'b' * 32)
        worker.return_value.start.assert_called_once()
