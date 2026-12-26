# SPDX-License-Identifier: GPL-3.0-or-later
import pathlib
import runpy
import unittest

guide = runpy.run_path(str(pathlib.Path(__file__).with_name("android-setup-check.py")))


class GuideTest(unittest.TestCase):
    def setUp(self):
        self.row = {"package": guide["PACKAGE"], "content-desc": "iOS 27, iPhone 14 · 10 GB to download",
                    "selected": "true", "bounds": "[48,200][672,400]"}
        self.detail = {"package": guide["PACKAGE"], "text": "iPhone 14 · 10 GB to download",
                       "bounds": "[64,300][626,360]"}
        self.button = {"package": guide["PACKAGE"], "text": "Start", "class": "android.widget.Button",
                       "enabled": "true", "clickable": "true", "bounds": "[410,1400][680,1500]"}

    def point(self, *nodes):
        return guide["start_point"](guide["panel"](nodes), 720, 1544)

    def test_grouped_and_separate_labels(self):
        for nodes in ([self.row], [self.detail], [self.row, self.detail]):
            self.assertEqual((545, 1450), self.point(*nodes, self.button))

    def test_no_guessing_from_unselected_or_covered_devices(self):
        self.assertIsNone(self.point({**self.row, "selected": "false"}, self.detail, self.button))
        self.assertIsNone(self.point(self.row, self.button, self.button))
        for update in ({"bounds": "[1,220][600,510]"}, {"bounds": "[0,1400][721,1500]"},
                       {"bounds": "[410,1400][680,1410]"}, {"text": "Download"}, {"enabled": "false"},
                       {"package": "com.android.systemui"}):
            self.assertIsNone(self.point(self.row, {**self.button, **update}))

    def test_welcome_diagnostics_omit_unknown_values(self):
        value = guide["summary"]([self.row, self.button, {"package": guide["PACKAGE"], "text": "private"},
                                  {"package": "secret"}, {**self.button, "bounds": "private"}])
        self.assertIn("phone-row=", value)
        self.assertIn("start=", value)
        self.assertNotIn("private", value)
        self.assertNotIn("secret", value)
