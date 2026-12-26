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
            query = mock.Mock(return_value=state)
            with mock.patch.dict(display.__globals__, adb=query):
                display(key, value)
            query.assert_called_once_with("shell", "wm", key)
            change = mock.Mock(side_effect=["", "", state])
            with mock.patch.dict(display.__globals__, adb=change):
                display(key, value)
            self.assertEqual(change.call_args_list[1], mock.call("shell", "wm", key, value))
        clamped = "Physical size: 1440x3088\nOverride size: 1440x1920"
        with mock.patch.dict(display.__globals__, adb=mock.Mock(side_effect=[clamped, "", clamped])):
            with self.assertRaisesRegex(RuntimeError, "1440x1920"):
                display("size", "1440x3088")

    def test_no_guessing_from_unselected_or_covered_devices(self):
        self.assertIsNone(self.point({**self.row, "selected": "false"}, self.detail, self.button))
        self.assertIsNone(self.point(self.row, self.button, self.button))
        for update in ({"bounds": "[1,220][600,510]"}, {"bounds": "[0,1400][721,1500]"},
                       {"bounds": "[410,1400][680,1410]"}, {"text": "Download"}, {"enabled": "false"},
                       {"package": "com.android.systemui"}):
            self.assertIsNone(self.point(self.row, {**self.button, **update}))

    def test_resize_has_no_tablet_or_undersized_intermediate_layout(self):
        width, height, density = 1440, 3088, 640
        visited = set()
        for w, h, dpi, steps in guide["display_steps"]():
            for key, value in steps:
                if key == "size":
                    width, height = map(int, value.split("x"))
                else:
                    self.assertEqual("density", key)
                    density = value
                self.assertGreaterEqual(width * 160 / density, 360)
                self.assertLess(width * 160 / density, 600)
            self.assertEqual((width, height, density), (w, h, dpi))
            visited.add((w, h, dpi))
        self.assertEqual({(1080, 2316, 480), (1440, 3088, 640), (720, 1544, 320)}, visited)
        self.assertEqual((1080, 2316, 480), (width, height, density))

    def test_missing_abi_does_not_pass_an_untested_launch(self):
        main = guide["main"]
        with mock.patch.dict(main.__globals__["os"].environ,
                             GITHUB_ACTIONS="true", ANDROID_SERIAL="emulator-5588"), \
                mock.patch.dict(main.__globals__, adb=mock.Mock(side_effect=["1", "x86_64"])), \
                self.assertRaisesRegex(SystemExit, "ARM64 translation unavailable"):
            main()

    def test_upgrade_uses_version_code_uid_and_private_marker(self):
        upgrade = guide["check_upgrade"]
        package = guide["PACKAGE"]
        for version, uid, error in (("123", "10112", False), ("1", "10112", True), ("123", "10113", True)):
            adb = mock.Mock(side_effect=["  versionCode=1 minSdk=33", "10112", "", "", "101342", "Success",
                                         "  versionCode=" + version + " targetSdk=37", uid, "101342"])
            with mock.patch.dict(upgrade.__globals__, adb=adb):
                if error:
                    with self.assertRaisesRegex(RuntimeError, "higher version"):
                        upgrade()
                    self.assertNotIn("stat", adb.call_args.args)
                else:
                    upgrade()
                    self.assertIn(mock.call("install", "--no-incremental", "-r", "-t",
                                            "build/apk/idroid.apk", timeout=120), adb.call_args_list)
                    adb.assert_called_with("shell", "run-as", package, "stat", "-c", "%i", "files/upgrade-test")
        adb = mock.Mock(side_effect=["versionCode=1", "10112", "", "", "101342", "Success",
                                     "versionCode=2", "10112", "101343"])
        with mock.patch.dict(upgrade.__globals__, adb=adb), self.assertRaisesRegex(RuntimeError, "private file"):
            upgrade()

    def test_upgrade_stops_before_writing_on_wrong_or_ambiguous_build(self):
        upgrade = guide["check_upgrade"]
        for status in ("versionCode=33", "longVersionCode=1", "versionCode=1\n versionCode=2", "versionCode=1x"):
            adb = mock.Mock(return_value=status)
            with mock.patch.dict(upgrade.__globals__, adb=adb), self.assertRaises(RuntimeError):
                upgrade()
            self.assertEqual(adb.call_count, 1)

    def test_system_dialog_reports_only_known_roles(self):
        value = guide["summary"]([
            {"package": "android", "text": "System UI isn’t responding (private)",
             "resource-id": "android:id/alertTitle"},
            {"package": "android", "text": "Wait", "resource-id": "android:id/aerr_wait"},
            {"package": "private", "text": "S23 Lab", "resource-id": "android:id/aerr_close"}])
        self.assertEqual(set(value.split()), {"nodes=3", "panel=0", "android", "not-responding",
                                             "aerr_wait", "alertTitle", "system-ui"})

    def test_crash_counts_do_not_log_app_or_event_details(self):
        counts = guide["android_failures"]
        event = "I/am_anr  (  514): [0,312," + guide["PACKAGE"] + ":guest,123,private]\n"
        self.assertEqual(counts(event * 2 + "I/am_crash: [0,432,com.android.systemui,1,private]\n"
                                "I/am_anr: [0,10,unrelated,7,private]\nI/am_kill: [0,7,other,0]"),
                         "other-am_anr=1 panel-am_anr=2 system-ui-am_crash=1")
        self.assertEqual(counts("I/am_crash: malformed"), "no recorded crash or ANR")

    def test_links_are_package_scoped_without_launching_the_handler(self):
        check = guide["check_link_filters"]
        handler = guide["PACKAGE"] + "/dev.idroid.panel.SendActivity"
        query = mock.Mock(side_effect=[handler] * 3 + ["No activities found"] * 6)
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
