# SPDX-License-Identifier: GPL-3.0-or-later
"""Host checks for the device fixture, including real Mach-O load commands with the NDK."""
import json
import os
from pathlib import Path
import plistlib
import runpy
import stat
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile
import zlib

ROOT = Path(__file__).resolve().parents[2]
SMOKE = ROOT / "scripts/ipa-smoke.py"
PROBE = runpy.run_path(str(SMOKE))


class Lifecycle(unittest.TestCase):
    def test_update_keeps_the_session_button_and_audio_checks(self):
        session = PROBE["build_session"]
        builders = {name: mock.Mock() for name in ("build_ipa", "build_group", "build_developer", "build_camera")}
        out = Path("test-session")
        with mock.patch.dict(session.__globals__, builders):
            session(out)
        both = [mock.call(out, n, session=True) for n in (1, 2)]
        self.assertEqual(builders["build_ipa"].call_args_list, both)
        self.assertEqual(builders["build_group"].call_args_list,
                         both + [mock.call(out, 1, isolated=True, session=True)])
        for name in ("build_developer", "build_camera"):
            builders[name].assert_called_once_with(out, session=True)

    def test_separate_catalog_and_bundle_fixtures(self):
        with tempfile.TemporaryDirectory() as tmp:
            catalog, app = Path(tmp) / "Checks.xcassets", Path(tmp) / "DevProbe.app"
            app.mkdir()
            PROBE["session_resources"](catalog, app)
            self.assertEqual(list(app.iterdir()), [app / "LooseChip@3x.png"])
            images = catalog / "ProbeChip.imageset"
            definitions = json.loads((images / "Contents.json").read_text())["images"]
            self.assertEqual([entry["scale"] for entry in definitions], ["1x", "2x", "3x"])
            for scale, entry in enumerate(definitions, start=1):
                data = (images / entry["filename"]).read_bytes()
                self.assertEqual(data[:8], b"\x89PNG\r\n\x1a\n")
                self.assertEqual(struct.unpack(">II", data[16:24]), (6 * scale, 4 * scale))
                size = struct.unpack(">I", data[33:37])[0]
                self.assertEqual(data[37:41], b"IDAT")
                self.assertEqual(len(zlib.decompress(data[41:41+size])), (1 + 18 * scale) * 4 * scale)
            self.assertEqual((app / "LooseChip@3x.png").read_bytes(), data)

    def test_camera_probe(self):
        meta = PROBE["camera_metadata"]()
        self.assertNotEqual(meta["CFBundleIdentifier"], PROBE["metadata"](1)["CFBundleIdentifier"])
        self.assertIn("NSCameraUsageDescription", meta)
        self.assertNotIn("NSMicrophoneUsageDescription", meta)
        self.assertNotIn("UIFileSharingEnabled", meta)
        capture = PROBE["camera_metadata"](session=True)
        self.assertEqual(capture["CFBundleExecutable"], "CamRunner")
        self.assertEqual(capture["CFBundleDisplayName"], "CameraProbe")
        self.assertEqual(capture["NSCameraUsageDescription"], "View a synthetic camera test pattern.")
        self.assertNotIn("NSMicrophoneUsageDescription", capture)
        self.assertEqual(meta["CFBundleExecutable"], "Runner")

    def test_developer_probe(self):
        meta = PROBE["developer_metadata"]()
        self.assertNotIn(meta["CFBundleIdentifier"],
                         {PROBE["metadata"](1)["CFBundleIdentifier"], PROBE["camera_metadata"]()["CFBundleIdentifier"]})
        self.assertTrue(meta["CADisableMinimumFrameDurationOnPhone"])
        self.assertNotIn("ProbeScene", str(meta["UIApplicationSceneManifest"]))
        self.assertFalse(any(k.endswith("UsageDescription") for k in meta))
        self.assertNotIn("UIFileSharingEnabled", meta)
        self.assertNotIn("UISupportsDocumentBrowser", meta)
        self.assertNotIn("CFBundleDocumentTypes", meta)
        disposable = PROBE["developer_metadata"](session=True)
        self.assertEqual(disposable["CFBundleExecutable"], "DevRunner")
        for key in ("UIFileSharingEnabled", "LSSupportsOpeningDocumentsInPlace", "UISupportsDocumentBrowser"):
            self.assertIs(disposable[key], True)
        doc, = disposable["CFBundleDocumentTypes"]
        self.assertEqual(doc["CFBundleTypeRole"], "Viewer")
        self.assertEqual(doc["LSHandlerRank"], "Alternate")
        self.assertEqual(doc["LSItemContentTypes"], ["public.audio"])
        self.assertEqual(plistlib.loads(plistlib.dumps(disposable)), disposable)

    def test_group_pair(self):
        entitlements = PROBE["probe_entitlements"]
        key = "com.apple.security.application-groups"
        for version in (1, 2):
            child, parent = PROBE["group_parts"](version)
            self.assertEqual(child[0], "PlugIns/Reader.appex")
            self.assertIn("-fapplication-extension", child[2])
            self.assertEqual(child[1]["CFBundleVersion"], str(version))
            self.assertEqual(child[1]["CFBundleIdentifier"], parent[1]["CFBundleIdentifier"] + ".share")
            app, ext = [entitlements(part[1]["CFBundleIdentifier"], False) for part in (parent, child)]
            self.assertEqual(app[key], ext[key])
            self.assertNotEqual(app["keychain-access-groups"], ext["keychain-access-groups"])
            self.assertEqual(plistlib.loads(plistlib.dumps(child[1])), child[1])
        control, = PROBE["group_parts"](1, isolated=True)
        self.assertNotIn(key, entitlements(control[1]["CFBundleIdentifier"], True))
        self.assertIn("-DISOLATION_PROBE", control[2])

    def test_trials(self):
        with tempfile.TemporaryDirectory() as tmp:
            record = Path(tmp) / "LaunchTrials.json"
            valid = [dict(build=version, taps=2, seconds=31, lateTap=True) for version in (1, 1, 2)]
            for trials, ok in [(valid, True), (valid[:2], False), (valid[2:], False), ([], False)]:
                record.write_text(json.dumps(trials), encoding="utf-8")
                result = subprocess.run([sys.executable, SMOKE, "--check", record], capture_output=True)
                self.assertEqual(result.returncode == 0, ok, result.stderr)
            for change in (dict(build=1), dict(seconds=29), dict(taps=1), dict(lateTap=False)):
                with self.assertRaises(ValueError):
                    PROBE["check"](valid[:2] + [dict(valid[2], **change)])

    @unittest.skipUnless(os.environ.get("ANDROID_NDK") and sys.platform.startswith("linux"), "Linux NDK")
    def test_linked_image(self):
        # A load-only specimen. It is never launched and does not need an Apple SDK.
        tools = Path(os.environ["ANDROID_NDK"]) / "toolchains/llvm/prebuilt/linux-x86_64/bin"
        cc = [tools / "clang", "-target", "arm64-apple-ios16.0", "-c"]
        ld = [tools / "ld64.lld", "-arch", "arm64", "-platform_version", "ios", "16.0", "16.0"]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dylib, runner = root / "Version.dylib", root / "Runner"
            subprocess.run([*cc, "-DPROBE_BUILD=1", ROOT / "tests/sideload/Version.c", "-o", root / "v.o"], check=True)
            subprocess.run([*ld, "-dylib", root / "v.o", "-install_name",
                            "@executable_path/Frameworks/Current.dylib", "-o", dylib], check=True)
            subprocess.run([*cc, "-x", "c", "-", "-o", root / "m.o"], check=True,
                           input=b"extern int probeBuild(void); int (*f)(void)=probeBuild; int main(void){return f();}")
            subprocess.run([*ld, root / "m.o", dylib, "-o", runner], check=True)
            app = "Payload/LaunchProbe.app/"
            ipa = root / "Probe.ipa"
            link = zipfile.ZipInfo(app + "Frameworks/Current.dylib")
            link.create_system = 3
            link.external_attr = (stat.S_IFLNK | 0o777) << 16
            for complete in (False, True):
                with zipfile.ZipFile(ipa, "w") as z:
                    z.writestr(app + "Info.plist", plistlib.dumps(PROBE["metadata"](1)))
                    z.write(runner, app + "Runner")
                    z.write(dylib, app + "Frameworks/Version.dylib")
                    if complete:
                        z.writestr(link, "Version.dylib")
                result = subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa, "--extract", tmp],
                                        capture_output=True)
                self.assertEqual(result.returncode, 0 if complete else 3, result.stderr)
                if complete:
                    self.assertEqual((root / link.filename).read_bytes(), dylib.read_bytes())
                else:
                    self.assertFalse((root / "Payload").exists())
