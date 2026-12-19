#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build app, camera and SwiftUI device IPAs on macOS, or check a device-exported lifecycle record anywhere."""
import argparse
import json
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "tests/sideload"


def metadata(build):
    scene = {"UISceneConfigurationName": "Default", "UISceneDelegateClassName": "ProbeScene"}
    return dict(CFBundleIdentifier="dev.idroid.tests.launch", CFBundleExecutable="Runner",
                CFBundleName="LaunchProbe", CFBundlePackageType="APPL", CFBundleVersion=str(build),
                CFBundleShortVersionString=f"1.{build}", CFBundleSupportedPlatforms=["iPhoneOS"],
                UIDeviceFamily=[1, 2], MinimumOSVersion="16.0", LSRequiresIPhoneOS=True,
                UIFileSharingEnabled=True, LSSupportsOpeningDocumentsInPlace=True, UILaunchScreen={},
                UIApplicationSceneManifest={"UISceneConfigurations": {"UIWindowSceneSessionRoleApplication": [scene]}})


def camera_metadata():
    result = metadata(1)
    result.update(CFBundleIdentifier="dev.idroid.tests.camera", CFBundleName="CameraProbe",
                  NSCameraUsageDescription="Show a local preview and count incoming frames. No media is saved.")
    result.pop("UIFileSharingEnabled")
    result.pop("LSSupportsOpeningDocumentsInPlace")
    return result


def developer_metadata():
    result = metadata(1)
    result.update(CFBundleIdentifier="dev.idroid.tests.developer", CFBundleName="DevProbe",
                  CADisableMinimumFrameDurationOnPhone=True,
                  UIApplicationSceneManifest={"UIApplicationSupportsMultipleScenes": False,
                                              "UISceneConfigurations": {}})
    result.pop("UIFileSharingEnabled")
    result.pop("LSSupportsOpeningDocumentsInPlace")
    return result


def build_developer(out):
    sdk = subprocess.check_output(["xcrun", "--sdk", "iphoneos", "--show-sdk-path"], text=True).strip()
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / "Payload/DevProbe.app"
        app.mkdir(parents=True)
        (app / "Info.plist").write_bytes(plistlib.dumps(developer_metadata()))
        subprocess.run(["xcrun", "--sdk", "iphoneos", "swiftc", "-parse-as-library", "-swift-version", "5",
                        "-target", "arm64-apple-ios16.0", "-sdk", sdk, "-O", "-module-name", "DevProbe",
                        SRC / "DevProbe.swift", "-Xlinker", "-rpath", "-Xlinker", "/usr/lib/swift",
                        "-o", app / "Runner"], check=True)
        ipa = Path(tmp) / "DevProbe.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / ipa.name).write_bytes(ipa.read_bytes())


def build_camera(out):
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / "Payload/CameraProbe.app"
        app.mkdir(parents=True)
        (app / "Info.plist").write_bytes(plistlib.dumps(camera_metadata()))
        subprocess.run(["xcrun", "--sdk", "iphoneos", "clang", "-arch", "arm64",
                        "-miphoneos-version-min=16.0", "-Wall", "-fobjc-arc", SRC / "CameraProbe.m",
                        "-framework", "UIKit", "-framework", "Foundation", "-framework", "AVFoundation",
                        "-framework", "CoreMedia", "-framework", "CoreVideo", "-framework", "QuartzCore",
                        "-o", app / "Runner"], check=True)
        ipa = Path(tmp) / "CameraProbe.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / ipa.name).write_bytes(ipa.read_bytes())


def build_ipa(out, build):
    cc = ["xcrun", "--sdk", "iphoneos", "clang", "-arch", "arm64", "-miphoneos-version-min=16.0", "-Wall"]
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / "Payload/LaunchProbe.app"
        libs = app / "Frameworks"
        libs.mkdir(parents=True)
        (app / "Info.plist").write_bytes(plistlib.dumps(metadata(build)))
        lib = libs / "Version.dylib"
        subprocess.run([*cc, "-dynamiclib", f"-DPROBE_BUILD={build}", SRC / "Version.c",
                        "-install_name", "@executable_path/Frameworks/Current.dylib", "-o", lib], check=True)
        (libs / "Current.dylib").symlink_to(lib.name)
        subprocess.run([*cc, "-fobjc-arc", SRC / "Probe.m", lib, "-framework", "UIKit", "-framework",
                        "Foundation", "-o", app / "Runner"], check=True)
        ipa = Path(tmp) / "LaunchProbe.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / f"LaunchProbe-{build}.ipa").write_bytes(ipa.read_bytes())


def check(records):
    if not isinstance(records, list) or len(records) != 3:
        raise ValueError("Expected three runs in one data container (install, relaunch, update)")
    for i, (run, version) in enumerate(zip(records, (1, 1, 2)), 1):
        if not isinstance(run, dict) or any(type(run.get(k)) is not int for k in ("build", "seconds", "taps")):
            raise ValueError(f"Run {i} has incomplete measurements")
        if run["build"] != version or run["seconds"] < 30 or run["taps"] < 2 or run.get("lateTap") is not True:
            raise ValueError(f"Run {i} requires build {version}, two taps including one after 30 seconds")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--build", action="store_true")
    mode.add_argument("--check", type=Path, metavar="LaunchTrials.json")
    args = parser.parse_args()
    if args.build:
        for version in (1, 2):
            build_ipa(ROOT / "build/sideload", version)
        build_camera(ROOT / "build/sideload")
        build_developer(ROOT / "build/sideload")
    else:
        try:
            check(json.loads(args.check.read_text(encoding="utf-8")))
        except (ValueError, OSError) as error:
            parser.error(str(error))
        print("Recorded install, relaunch and update each reached 30 seconds and registered two or more taps.")
