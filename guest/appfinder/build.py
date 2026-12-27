#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build the optional App Finder IPA with the public iPhone SDK."""
import argparse
from pathlib import Path
import platform
import plistlib
import subprocess
import sys
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def metadata():
    return dict(CFBundleIdentifier="dev.shahrdazri.s23lab.appfinder", CFBundleExecutable="AppFinder",
                CFBundleName="App Finder", CFBundleDisplayName="App Finder", CFBundlePackageType="APPL",
                CFBundleVersion="8", CFBundleShortVersionString="1.0.7", CFBundleSupportedPlatforms=["iPhoneOS"],
                UIDeviceFamily=[1], MinimumOSVersion="16.0", LSRequiresIPhoneOS=True, UILaunchScreen={},
                CFBundleIcons={"CFBundlePrimaryIcon": {"CFBundleIconFiles": ["Finder60"]}},
                UIApplicationSceneManifest={"UIApplicationSupportsMultipleScenes": False, "UISceneConfigurations": {}})


def package(app, ipa, executable):
    # The APK and the disposable guest build this IPA independently. Do
    # not bake the worker's wall clock, permissions or UID into the ZIP.
    with ZipFile(ipa, "w") as archive:
        for path in sorted(app.rglob("*")):
            if path.is_symlink():
                raise ValueError("unexpected link in App Finder bundle")
            if path.is_file():
                info = ZipInfo("Payload/" + app.name + "/" + path.relative_to(app).as_posix())
                info.create_system = 3
                info.external_attr = (0o100755 if path == app / executable else 0o100644) << 16
                archive.writestr(info, path.read_bytes(), compress_type=ZIP_DEFLATED)


def build(dest):
    with tempfile.TemporaryDirectory() as directory:
        scratch = Path(directory)
        app = scratch / "Payload/AppFinder.app"
        app.mkdir(parents=True)
        core = [HERE / "Catalog.swift", HERE / "Download.swift"]
        host = ["xcrun", "--sdk", "macosx", "swiftc", "-parse-as-library", "-swift-version", "5",
                "-target", platform.machine() + "-apple-macos13.0"]
        check = scratch / "test"
        subprocess.run([*host, *core, ROOT / "tests/host/appfindertest.swift", "-o", check], check=True)
        subprocess.run([check], check=True)
        subprocess.run([*host, HERE / "Icon.swift", "-o", scratch / "icon"], check=True)
        subprocess.run([scratch / "icon", app], check=True)
        info = metadata()
        (app / "Info.plist").write_bytes(plistlib.dumps(info))
        sdk = subprocess.check_output(["xcrun", "--sdk", "iphoneos", "--show-sdk-path"], text=True).strip()
        subprocess.run(["xcrun", "--sdk", "iphoneos", "swiftc", "-parse-as-library", "-swift-version", "5",
                        "-target", "arm64-apple-ios16.0", "-sdk", sdk, "-O", "-module-name", "AppFinder",
                        *core, HERE / "AppFinder.swift", HERE / "ListingView.swift", HERE / "StoreSheet.swift",
                        "-Xlinker", "-rpath", "-Xlinker", "/usr/lib/swift",
                        "-o", app / info["CFBundleExecutable"]], check=True)
        ipa = scratch / "AppFinder.ipa"
        package(app, ipa, info["CFBundleExecutable"])
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        dest.mkdir(parents=True, exist_ok=True)
        (dest / ipa.name).write_bytes(ipa.read_bytes())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, nargs="?", default=ROOT / "build/appfinder")
    build(parser.parse_args().directory)
