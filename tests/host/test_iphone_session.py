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
                for value in (b"K", b"P", b"I", b"T", b"U"):
                    check["command"](path.parent, value)
                    self.assertEqual(reader.read(1), value)
                for invalid in (b"", b"A", b"PI", b"L", b"[s1]"):
                    with self.assertRaises(ValueError):
                        check["command"](path.parent, invalid)

    def test_foreground_and_record_are_exact(self):
        with tempfile.TemporaryDirectory() as temp:
            kernel = Path(temp) / "ikernel"
            front = Path(temp) / "root/private/var/idroid/session-front"
            front.parent.mkdir(parents=True)
            self.assertFalse(check["foreground"](kernel, b"L"))
            front.write_bytes(b"Load")
            self.assertFalse(check["foreground"](kernel, b"L"))
            front.write_bytes(b"L")
            self.assertTrue(check["foreground"](kernel, b"L"))
            mobile = Path(temp) / "root/private/var/mobile"
            record = mobile / "Containers/Data/Application/sample/Documents/LaunchTrials.json"
            record.parent.mkdir(parents=True)
            for invalid in ("[", "null", "[]", "[{}]", '[{"build":2}]', " " * 4096 + '[{"build":1}]'):
                record.write_text(invalid)
                self.assertEqual(check["probe_record"](mobile), {})
            record.write_text('[{"build":1,"taps":1}]')
            self.assertEqual(check["probe_record"](mobile)["taps"], 1)

    def test_labels_only(self):
        flags = check["screen_flags"]
        self.assertEqual(flags(b"P", "Apple Account\nSign In Manually\nuser@example.org"), ("account", "sign-in"))
        self.assertEqual(flags(b"U", "Create your Apple Account\nFirst Name"), ("account", "sign-up-form"))
        self.assertEqual(flags(b"I", "Cannot Connect. Retry"), ("connection-error", "retry"))
        self.assertEqual(flags(b"T", "TestFlight\nGet\nRatings\nSecret info"),
                         ("testflight-title", "get-button-text", "product-details"))
        self.assertEqual(flags(b"T", "Today Games Apps Arcade Search"), ("store-tabs",))
        self.assertEqual(flags(b"I", "GETTING a game"), ())
        self.assertEqual(check["panel_flags"](b"I", (1, 1, 0, b"x")), ("invalid-frame",))

    def test_no_network_pass_from_a_page_alone(self):
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as temp, contextlib.redirect_stdout(out):
            path = Path(temp)
            (path / "session-catalog").write_text("+")
            self.assertFalse(check["network_evidence"](path))
            for flags in ("++-+-++", "++-++C+", "+++-+++", "private", "++++++++"):
                (path / "session-path").write_text(flags)
                self.assertFalse(check["network_evidence"](path))
            (path / "session-path").write_text("++-++++")
            self.assertTrue(check["network_evidence"](path))
            (path / "session-catalog").write_text("H")
            self.assertFalse(check["network_evidence"](path))
        self.assertNotIn("private", out.getvalue())

    def test_not_run_on_device(self):
        with mock.patch.dict(os.environ, {"IDROID_TARGET": "app"}, clear=True):
            with self.assertRaises(SystemExit):
                check["main"]()


if __name__ == "__main__":
    unittest.main()
