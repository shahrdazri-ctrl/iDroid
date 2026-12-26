# SPDX-License-Identifier: GPL-3.0-or-later
"""The manual session accepts only a fresh iPhone and fixed diagnostics."""
import contextlib
import io
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest import mock


with mock.patch.object(sys, "path", list(sys.path)):
    check = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/iphone-session.py"))


class SessionTest(unittest.TestCase):
    def test_no_raw_input_in_output(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            self.assertEqual(check["report"](b"A++-R+DH"), "++-R+DH")
            for invalid in (b"B", b"secret!!", b"A+++????", b"A++-++\xff+", b"A++-R+DHexcess"):
                with self.assertRaises(RuntimeError):
                    check["report"](invalid)
        self.assertIn("App Store registration  ok", output.getvalue())
        self.assertIn("account.apple.com  redirect", output.getvalue())
        self.assertNotIn("secret", output.getvalue())
        self.assertNotIn("excess", output.getvalue())

    def test_fixed_actions(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "quick-actions.fifo"
            path.write_bytes(b"regular")
            with self.assertRaises(RuntimeError):
                check["command"](path.parent, b"K")
            self.assertEqual(path.read_bytes(), b"regular")
            path.unlink()
            os.mkfifo(path, 0o600)
            with open(path, "rb", buffering=0, opener=lambda p, flags: os.open(p, flags | os.O_NONBLOCK)) as reader:
                for value in (b"K", b"P", b"I"):
                    check["command"](path.parent, value)
                    self.assertEqual(reader.read(1), value)
                for invalid in (b"", b"U", b"PI", b"T", b"[s1]"):
                    with self.assertRaises(ValueError):
                        check["command"](path.parent, invalid)

    def test_not_run_on_device(self):
        with mock.patch.dict(os.environ, {"IDROID_TARGET": "app"}, clear=True):
            with self.assertRaises(SystemExit):
                check["main"]()


if __name__ == "__main__":
    unittest.main()
