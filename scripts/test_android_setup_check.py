# SPDX-License-Identifier: GPL-3.0-or-later
import pathlib
import runpy
import unittest
from unittest import mock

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

    def test_discard_older_size_and_wait_for_repeat(self):
        self.assertIsNone(guide["start_point"]([self.row, self.button], 1440, 3088))
        frames = [[self.row, b] for b in (
            self.button, {**self.button, "bounds": "[412,1402][680,1500]"},
            self.button, {**self.button, "enabled": "false"}, self.button, self.button)]
        get_frame = mock.Mock(side_effect=frames)
        wait = guide["wait"]
        with mock.patch.dict(wait.__globals__, fields=get_frame, time=mock.Mock()):
            self.assertEqual((545, 1450), wait("test", lambda nodes: self.point(*nodes), "start", stable=True))
            self.assertEqual(6, get_frame.call_count)

    def test_check_effective_size_and_density_including_clamping(self):
        display = guide["display_setting"]
        for key, value, state in (
                ("size", "1080x2316", "Physical size: 1440x3088\r\nOverride size: 1080x2316"),
                ("density", 640, "Physical density: 640"),
                ("density", 320, "Physical density: 640\nOverride density: 320")):
            with mock.patch.dict(display.__globals__, adb=mock.Mock(side_effect=["", state])):
                display(key, value)
        clamped = "Physical size: 1440x3088\nOverride size: 1440x1920"
        with mock.patch.dict(display.__globals__, adb=mock.Mock(side_effect=["", clamped])):
            with self.assertRaisesRegex(RuntimeError, "1440x1920"):
                display("size", "1440x3088")

    def test_no_guessing_from_unselected_or_covered_devices(self):
        self.assertIsNone(self.point({**self.row, "selected": "false"}, self.detail, self.button))
        self.assertIsNone(self.point(self.row, self.button, self.button))
        for update in ({"bounds": "[1,220][600,510]"}, {"bounds": "[0,1400][721,1500]"},
                       {"bounds": "[410,1400][680,1410]"}, {"text": "Download"}, {"enabled": "false"},
                       {"package": "com.android.systemui"}):
            self.assertIsNone(self.point(self.row, {**self.button, **update}))

    def test_links_are_package_scoped_without_launching_the_handler(self):
        check = guide["check_link_filters"]
        handler = guide["PACKAGE"] + "/dev.idroid.panel.SendActivity"
        query = mock.Mock(side_effect=[handler] * 3 + ["No activities found"] * 5)
        with mock.patch.dict(check.__globals__, adb=query):
            check()
        for call in query.call_args_list:
            self.assertEqual(("shell", "cmd", "package", "query-activities"), call.args[:4])
            self.assertEqual(("-p", guide["PACKAGE"]), call.args[-2:])
        for result in (handler, "", handler + "\n" + handler):
            with mock.patch.dict(check.__globals__, adb=mock.Mock(return_value=result)):
                with self.assertRaises(RuntimeError):
                    check()

    def test_welcome_diagnostics_omit_unknown_values(self):
        value = guide["summary"]([self.row, self.button, {"package": guide["PACKAGE"], "text": "private"},
                                  {"package": "secret"}, {**self.button, "bounds": "private"}])
        self.assertIn("phone-row=", value)
        self.assertIn("start=", value)
        self.assertNotIn("private", value)
        self.assertNotIn("secret", value)
