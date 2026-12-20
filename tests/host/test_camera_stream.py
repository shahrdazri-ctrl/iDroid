# SPDX-License-Identifier: GPL-3.0-or-later
import io
from pathlib import Path
import runpy
import struct
import unittest
from unittest.mock import patch

receive = runpy.run_path(str(Path(__file__).resolve().parents[2] / "spikes/camera/test-stream.py"))["receive"]


def stream(y=80, gap=33333333, early=False):
    packet = bytearray(struct.pack("<4I", 8, 8, 16, 16))
    for i in range(12):
        shot = i in ((1, 2) if early else (6, 7))
        n = 256 if shot else 64
        packet.extend(struct.pack("<BQ", int(shot), i * gap))
        packet.extend(bytes([y]) * n + bytes([128]) * (n//2))
    return packet


class CameraStreamTest(unittest.TestCase):
    def test_burst(self):
        command = io.BytesIO()
        receive(io.BytesIO(stream()), command, "Camera", 2, 0)
        self.assertEqual(command.getvalue(), bytes([1, 1]))

    def test_pause_after_header(self):
        reader = io.BytesIO(stream())
        command = io.BytesIO()
        with patch("time.sleep") as sleep:
            sleep.side_effect = lambda _: self.assertEqual(reader.tell(), 16)
            receive(reader, command, "Camera", 2, 0, 20)
            sleep.assert_called_once_with(20)
        self.assertEqual(command.getvalue(), bytes([1, 1]))
        with patch("time.sleep"), self.assertRaises(EOFError):
            receive(io.BytesIO(stream()[:16]), io.BytesIO(), "Camera", 2, 0, 20)

    def test_black(self):
        for y in (16, 0):
            with self.assertRaisesRegex(RuntimeError, "uniform black"):
                receive(io.BytesIO(stream(y=y)), io.BytesIO(), "Camera", 2, 0)

    def test_short_and_stuck(self):
        for cutoff in (1, 17, 123):
            with self.assertRaises(EOFError):
                receive(io.BytesIO(stream()[:cutoff]), io.BytesIO(), "Camera", 2, 0)
        with self.assertRaises(ValueError):
            receive(io.BytesIO(stream(gap=0)), io.BytesIO(), "Camera", 2, 0)
        with self.assertRaisesRegex(RuntimeError, "unrequested"):
            receive(io.BytesIO(stream(early=True)), io.BytesIO(), "Camera", 2, 0)
