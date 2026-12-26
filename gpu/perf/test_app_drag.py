# SPDX-License-Identifier: GPL-3.0-or-later

import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("app-drag.sh")


PANEL = "dev.shahrdazri.s23lab/dev.idroid.panel.MainActivity"


class AppDragTest(unittest.TestCase):
    def measure(self, after, before="", layer="iDroid panel#42", *, focus=PANEL,
                size="Physical size: 1440x3088", mode="home", later=None, fail=False, middle="", input_fail=False):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Run the device heredoc locally. The first swipe changes the snapshot.
            for name, body in {
                "adb": 'shift 2; exec "$@"',
                "wm": 'echo "$SIZE"',
                "sleep": ":",
                "input": 'echo "$*" >> gestures; touch dragged; test -z "$INPUT_FAIL"',
                "dumpsys": """
case "$1 $2" in
    "window ") if test -f dragged; then FOCUS=$LATER; fi
        echo "mCurrentFocus=Window{01234 u0 $FOCUS}";;
    "SurfaceFlinger --list") echo "$LAYER";;
    "SurfaceFlinger --latency")
        echo 10000000
        if test -f dragged; then
            if test -s middle; then cat middle; : > middle; else cat after; fi
        else cat before; fi;;
esac""",
                "run-as": """
test "$1" = dev.shahrdazri.s23lab || exit 33
if test "$2" = stat; then
    echo 0
else
    for frames in 1 50 60; do
        echo "gpu-host: the display: $frames frames to the app in 1 s"
    done
fi""",
            }.items():
                command = root / name
                command.write_text("#!/bin/sh\n" + body + "\n")
                command.chmod(0o755)
            (root / "before").write_text(before)
            (root / "after").write_text(after)
            (root / "middle").write_text(middle)
            (root / "gestures").touch()
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"], LAYER=layer, LC_ALL="C",
                       FOCUS=focus, LATER=focus if later is None else later, SIZE=size,
                       INPUT_FAIL="1" if input_fail else "")
            result = subprocess.run(["bash", str(SCRIPT.resolve()), mode], cwd=tmp, env=env,
                                    capture_output=True, text=True, timeout=10)
            self.gestures = (root / "gestures").read_text().splitlines()
            if fail:
                self.assertNotEqual(result.returncode, 0)
                return result.stderr
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("110 frames in 2.00 s, 55.0 FPS delivered to the app", result.stdout)
            return result.stdout

    def test_phone_resolutions(self):
        for w, h in ((1440, 3088), (1080, 2316), (720, 1544)):
            for mode in ("home", "widgets"):
                with self.subTest(w=w, h=h, mode=mode):
                    size = f"Physical size: 1440x3088\nOverride size: {w}x{h}"
                    self.measure("", size=size, mode=mode, layer="")
                    x = w * 18 // 100
                    y = h * 58 // 100
                    pair = [f"swipe {w-x} {y} {x} {y} 850", f"swipe {x} {y} {w-x} {y} 850"]
                    self.assertEqual(self.gestures, (pair if mode == "home" else pair[::-1]) * 6)

    def test_wrong_focus(self):
        for focus in ("dev.idroid.panel/.MainActivity", "other." + PANEL, PANEL + "Dialog"):
            self.assertIn("lost focus", self.measure("", focus=focus, fail=True))
            self.assertEqual(self.gestures, [])
        self.assertIn("lost focus", self.measure("", later="com.android.settings/.Settings", fail=True))
        self.assertEqual(len(self.gestures), 1)

    def test_rejected_input(self):
        self.measure("", input_fail=True, fail=True)
        self.assertEqual(len(self.gestures), 1)

    def test_overlapping_history_at_120hz(self):
        def rows(start, stop):
            return "".join(f"1 {i*8333333} {i*8333333-1}\n" for i in range(start, stop))
        output = self.measure(rows(61, 189), middle=rows(1, 129))
        self.assertIn("SurfaceFlinger 187 gaps: 120.0 FPS, median 8.3 ms, p95 8.3 ms", output)

    def test_repeated_buffer(self):
        output = self.measure("""1 20000000 19000000
1 30000000 19000000
1 40000000 39000000
1 50000000 49000000
""")
        self.assertIn("SurfaceFlinger 2 gaps: 66.7 FPS, median 15.0 ms, p95 20.0 ms", output)

    def test_fresh_buffers(self):
        output = self.measure("""1 20000000 19000000
1 30000000 29000000
1 40000000 39000000
1 50000000 49000000
""")
        self.assertIn("SurfaceFlinger 3 gaps: 100.0 FPS, median 10.0 ms, p95 10.0 ms", output)

    def test_cutoff_and_shared_refresh(self):
        # The old buffer has rolled out of the history except for its repeat.
        # Both buffers at 40 ms count as seen, even if a repeat comes first in the dump.
        output = self.measure("""1 20000000 18000000
1 30000000 9000000
1 50000000 38000000
1 40000000 39000000
1 40000000 38000000
1 60000000 59000000
1 70000000 69000000
""", before="1 10000000 9000000\n1 20000000 19000000\n")
        self.assertIn("SurfaceFlinger 2 gaps: 66.7 FPS, median 15.0 ms, p95 20.0 ms", output)

    def test_empty_and_pending_slots_leave_too_few_gaps(self):
        output = self.measure("""1 10000000 9000000
0 20000000 19000000
1 30000000 0
9223372036854775807 40000000 39000000
1 50000000 9223372036854775807
1 9223372036854775807 59000000
1 70000000 69000000
""")
        self.assertNotIn("SurfaceFlinger", output)

    def test_missing_layer(self):
        self.assertNotIn("SurfaceFlinger", self.measure("", layer=""))


if __name__ == "__main__":
    unittest.main()
