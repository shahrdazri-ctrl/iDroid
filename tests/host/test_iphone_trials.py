# SPDX-License-Identifier: GPL-3.0-or-later
"""No iPhone required. Exercise the data and launch guards on synthetic app containers."""
import contextlib
import io
import json
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest import mock

with mock.patch.object(sys, "path", list(sys.path)):
    session = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/iphone-session.py"))
trials = session["iphone_trials"]


class UpdateTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.home = Path(work.name)
        self.mobile = self.home / "root/private/var/mobile"
        self.data = self.mobile / "Containers/Data/Application"
        self.docs = self.data / "sample/Documents"
        self.docs.mkdir(parents=True)
        self.record = self.docs / "LaunchTrials.json"
        self.kernel = self.home / "ikernel"
        self.state = self.mobile.parent / "idroid"
        self.state.mkdir()

    def test_distinguish_install_relaunch_and_update(self):
        history = [{"build": version, "seconds": 31, "taps": 2, "lateTap": True} for version in (1, 1, 2)]
        for index in (1, 2, 3):
            self.record.write_text(json.dumps(history[:index]))
            for observed in (1, 2, 3):
                self.assertEqual(trials.trial_record(self.mobile, observed),
                                 history[index - 1] if observed == index else {})
        for change in ({"build": True}, {"build": 2}, {"seconds": 29}, {"taps": 1}, {"taps": "2"},
                       {"taps": True}, {"lateTap": False}, {"lateTap": 1}):
            self.record.write_text(json.dumps([history[0], {**history[1], **change}, history[2]]))
            self.assertEqual(trials.trial_record(self.mobile, 3), {}, change)
        self.record.write_text(json.dumps(history))
        duplicate = self.data / "another/Documents"
        duplicate.mkdir(parents=True)
        (duplicate / self.record.name).symlink_to(self.record)
        self.assertEqual(trials.trial_record(self.mobile, 3), {})

    def test_group_result_requires_the_current_launch(self):
        marker = self.docs / "GroupProbe-result"
        self.assertIsNone(trials.group_status(self.mobile, 1))
        marker.write_bytes(b"1")
        self.assertEqual(trials.group_status(self.mobile, 1), "created")
        self.assertIsNone(trials.group_status(self.mobile, 2))
        marker.write_bytes(b"2")
        self.assertEqual(trials.group_status(self.mobile, 2), "persisted")
        self.assertIsNone(trials.group_status(self.mobile, 3))
        marker.write_bytes(b"3")
        self.assertEqual(trials.group_status(self.mobile, 3), "persisted")
        marker.write_bytes(b"P")
        self.assertEqual(trials.group_status(self.mobile, 3), "persistence mismatch")
        for code, reason in ((b"F", "group file missing"), (b"H", "group preference missing"),
                             (b"L", "private preference differs"), (b"U", "group preference differs"),
                             (b"D", "group file differs")):
            marker.write_bytes(code)
            self.assertEqual(trials.group_status(self.mobile, 3), reason)
        marker.write_bytes(b"3private@example.com")
        self.assertEqual(trials.group_status(self.mobile, 3), "unexpected marker")
        other = self.docs / "IsolationProbe-result"
        other.write_bytes(b"-")
        self.assertNotEqual(trials.group_status(self.mobile, 1, True), "isolated")
        other.write_bytes(b"+")
        self.assertEqual(trials.group_status(self.mobile, 1, True), "isolated")

    def test_group_status_must_follow_registration_and_visible_frames(self):
        observe = session["group_trial"]
        frames = mock.Mock(closed=False, count=1)
        trigger = self.state / "session-group"
        status = self.state / "session-group-launch"
        marker = self.docs / "GroupProbe-result"
        for active, code, fresh, success in ((True, "++", True, True), (False, "++", True, False),
                                            (True, "+-", True, False), (True, "++", False, False)):
            def wait(proc, timeout, condition):
                self.assertTrue(trigger.exists())
                trigger.unlink()
                status.write_text(code)
                marker.write_text("2")
                if fresh:
                    frames.count += 1
                return condition()
            with mock.patch("time.sleep"), contextlib.redirect_stdout(io.StringIO()), \
                    mock.patch.dict(observe.__globals__, wait_for=wait, foreground=lambda *_: active,
                                    home_button=lambda *_: None, install_probe=mock.Mock(side_effect=AssertionError)):
                self.assertIs(observe(None, self.kernel, None, frames, 2), success)

    def test_relaunch_never_reinstalls_and_failures_stay_visible(self):
        run = session["lifecycle_checks"]
        stage, sideload, group = mock.Mock(return_value="id"), mock.Mock(), mock.Mock(return_value=True)
        with mock.patch.dict(run.__globals__, stage_probe=stage, sideload=sideload, group_trial=group):
            self.assertEqual(run(None, self.kernel, None, None, 1), [])
            sideload.assert_not_called()
            self.assertEqual(group.call_count, 2)
            audio = self.home / "audio"
            self.assertEqual(run(None, self.kernel, None, None, 2, audio), [])
            stage.assert_not_called()
            self.assertEqual(sideload.call_args.args[-3:], (None, audio, 2))
            output = io.StringIO()
            sideload.side_effect = RuntimeError("private@example.com")
            group.return_value = False
            with contextlib.redirect_stdout(output):
                self.assertEqual(run(None, self.kernel, None, None, 3),
                                 ["LaunchProbe run 3", "GroupProbe run 3"])
            self.assertNotIn("private@", output.getvalue())
            stage.assert_called_once_with(self.home, "LaunchProbe-2.ipa")


if __name__ == "__main__":
    unittest.main()
