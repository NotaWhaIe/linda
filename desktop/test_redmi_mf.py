import socket
import threading
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from collections import deque
from redmi_mf import Demand
from webcam import microphone


class Remote(unittest.TestCase):
    def test_short_probe_does_not_activate(self):
        demand = Demand()
        demand.sample(2)
        demand.sample(2.2)
        self.assertEqual('-', demand.current(2.5))

    def test_token_stable_until_frames_stop(self):
        demand = Demand()
        for i in range(10):
            demand.sample(i / 10)
        token = demand.current(1)
        self.assertNotEqual('-', token)
        demand.sample(1.2)
        self.assertEqual(token, demand.current(1.3))
        self.assertEqual('-', demand.current(3))
        demand.sample(3)
        for i in range(1, 10):
            demand.sample(3 + i / 10)
        self.assertNotIn(demand.current(4), ('-', token))

    def test_sparse_polling_and_short_bursts(self):
        demand = Demand()
        for second in range(20):
            for i in range(12):
                demand.sample(second + i / 20)
            self.assertEqual('-', demand.current(second + .6))

    def test_polling_does_not_extend_session(self):
        demand = Demand()
        for i in range(20):
            demand.sample(i / 10)
        for i in range(3, 10):
            demand.sample(i)
        self.assertEqual('-', demand.current(9))

    def test_audio_has_own_key_and_no_residual_samples(self):
        left, right = socket.socketpair()
        class Sink:
            samples = deque(maxlen=4)
            def running(self):
                return True
        with tempfile.TemporaryDirectory() as folder, left, right, patch(
                'webcam.socket.create_connection', return_value=right):
            left.sendall(bytes(1920))
            left.shutdown(socket.SHUT_WR)
            microphone(1, 'f' * 32, Path(folder), threading.Event(), Sink())
            self.assertEqual(b'f' * 32 + b'M', left.recv(33))
            self.assertEqual(b'+', left.recv(1))
            self.assertFalse(Sink.samples)
            self.assertEqual('off', (Path(folder) / 'microphone.txt').read_text().strip())
