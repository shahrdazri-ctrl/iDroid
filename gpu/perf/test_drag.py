# SPDX-License-Identifier: GPL-3.0-or-later

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent


class DragTest(unittest.TestCase):
    def drag(self, failure="", baseline="frames: 61 swaps/s\n", sample="frames: 55 swaps/s\n",
             size="Physical size: 1440x3088", focus="dev.shahrdazri.s23lab/dev.idroid.panel.MainActivity"):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            perf = root / "gpu/perf"
            perf.mkdir(parents=True)
            for name in ("drag.sh", "present.py"):
                shutil.copy(HERE / name, perf)
            (root / "scripts").mkdir()
            (root / "scripts/panel.sh").write_text('echo "$*" >> panel.calls\n')
            (root / "boot.log").write_text(baseline)
            (root / "sample").write_text(sample)
            # Run the actual device log commands locally. Only the mock swipe
            # changes the log, between the two dsh calls.
            (root / "gpu/env.sh").write_text("""
REPO=$PWD
GPU_OUT=$PWD/out
gpu_target() { IOS_LOG=boot.log; }
dsh() {
    phase=before
    [ -f dragged ] && phase=after
    case "$FAILURE" in
        "$phase-transport-1") return 1 ;;
        "$phase-transport-33") return 33 ;;
        "$phase-missing") rm boot.log ;;
    esac
    sh -c "$1"
}
adb() {
    case "$2" in
        *topResumedActivity*) echo 'topResumedActivity=ActivityRecord{123 u0 dev.shahrdazri.s23lab/dev.idroid.panel.MainActivity t9}' ;;
        *--list*) echo 'iDroid panel#1' ;;
        *--latency-clear*|*gpuclk*) ;;
        *--latency*) printf '%s\\n' 16666667 '1 20000000 2' '3 36666667 4' ;;
        *'input swipe'*)
            su() {
                wm() { echo "$SIZE"; }
                dumpsys() { echo "mCurrentFocus=Window{0123 u0 $FOCUS}"; }
                input() { echo "$*" >> gestures; cat sample >> boot.log; touch dragged; }
                (eval "$2")
            }
            eval "$2" ;;
        *) return 1 ;;
    esac
}
""")
            result = subprocess.run(["bash", str(perf / "drag.sh"), "settings"], cwd=root,
                                    env={"FAILURE": failure, "SIZE": size, "FOCUS": focus}, text=True, capture_output=True,
                                    timeout=10)
            self.assertEqual((root / "panel.calls").read_text().splitlines()[-1], "key home")
            if failure:
                self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertEqual((root / "dragged").exists(), not failure.startswith("before"))
            self.gestures = (root / "gestures").read_text().splitlines() if (root / "gestures").exists() else []
            return result

    def test_panel_size(self):
        for w, h in ((1440, 3088), (1080, 2316), (720, 1544)):
            result = self.drag(size=f"Physical size: 1440x3088\nOverride size: {w}x{h}")
            self.assertEqual(result.returncode, 0, result.stderr)
            x, top, bottom = w // 2, h * 800 // 2656, h * 1900 // 2656
            self.assertEqual(self.gestures, [f"swipe {x} {bottom} {x} {top} 500",
                                             f"swipe {x} {top} {x} {bottom} 500"] * 4)

    def test_reject_unsafe_inputs(self):
        for size in ("", "Physical size: 3088x1440", "Physical size: 1440x3088; exit"):
            self.drag(failure="before-input", size=size)
            self.assertFalse(self.gestures)
        self.drag(failure="before-input", focus="dev.shahrdazri.s23lab/dev.idroid.panel.SettingsActivity")
        self.assertFalse(self.gestures)

    def test_log_failures(self):
        for phase in ("before", "after"):
            for cause in ("transport-1", "transport-33", "missing"):
                with self.subTest(phase=phase, cause=cause):
                    result = self.drag(f"{phase}-{cause}")
                    self.assertNotIn("61 swaps/s", result.stdout)

    def test_only_new_records(self):
        for baseline in ("starting\n", "frames: 61 swaps/s\n"):
            with self.subTest(baseline=baseline):
                result = self.drag(baseline=baseline)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("55 swaps/s", result.stdout)
                self.assertNotIn("61 swaps/s", result.stdout)
                self.assertIn("glass: 2 frames", result.stdout)

    def test_no_matching_records(self):
        result = self.drag(baseline="", sample="other log message\n")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("glass: 2 frames", result.stdout)


if __name__ == "__main__":
    unittest.main()
