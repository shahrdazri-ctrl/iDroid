#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build app, camera and SwiftUI device IPAs on macOS, or check a device-exported lifecycle record anywhere."""
import argparse
import json
from pathlib import Path
import plistlib
import struct
import subprocess
import sys
import tempfile
import zlib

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


def camera_metadata(*, session=False):
    result = metadata(1)
    result.update(CFBundleIdentifier="dev.idroid.tests.camera", CFBundleName="CameraProbe",
                  NSCameraUsageDescription="Show a local preview and count incoming frames. No media is saved.")
    if session:
        result.update(CFBundleExecutable="CamRunner", CFBundleDisplayName="CameraProbe",
                      NSCameraUsageDescription="View a synthetic camera test pattern.")
    result.pop("UIFileSharingEnabled")
    result.pop("LSSupportsOpeningDocumentsInPlace")
    return result


def developer_metadata(*, session=False):
    result = metadata(1)
    result.update(CFBundleIdentifier="dev.idroid.tests.developer", CFBundleName="DevProbe",
                  CADisableMinimumFrameDurationOnPhone=True,
                  UIApplicationSceneManifest={"UIApplicationSupportsMultipleScenes": False,
                                              "UISceneConfigurations": {}})
    if session:
        # Only the disposable guest publishes its own files and declares a
        # document browser. Never make this fixture the default audio app.
        result.update(CFBundleExecutable="DevRunner",
                      NSCameraUsageDescription="Check availability of test cameras without capturing images.",
                      UISupportsDocumentBrowser=True,
                      CFBundleDocumentTypes=[dict(CFBundleTypeName="Audio track", CFBundleTypeRole="Viewer",
                                                  LSHandlerRank="Alternate", LSItemContentTypes=["public.audio"])])
    else:
        result.pop("UIFileSharingEnabled")
        result.pop("LSSupportsOpeningDocumentsInPlace")
    return result


def group_parts(build, isolated=False):
    name = "IsolationProbe" if isolated else "GroupProbe"
    parent = metadata(build)
    parent.update(CFBundleIdentifier="dev.idroid.tests." + name.lower(), CFBundleName=name)
    parent.pop("UIFileSharingEnabled")
    parent.pop("LSSupportsOpeningDocumentsInPlace")
    if not isolated:
        extension = dict(parent)
        extension.pop("UIApplicationSceneManifest")
        extension.pop("UILaunchScreen")
        extension.pop("LSRequiresIPhoneOS")
        extension.update(CFBundleIdentifier=parent["CFBundleIdentifier"] + ".share",
                         CFBundleExecutable="Reader", CFBundleName="Read GroupProbe", CFBundlePackageType="XPC!",
                         NSExtension=dict(NSExtensionPointIdentifier="com.apple.share-services",
                                          NSExtensionPrincipalClass="GroupController",
                                          NSExtensionAttributes=dict(NSExtensionActivationRule=dict(
                                              NSExtensionActivationSupportsFileWithMaxCount=1))))
        yield "PlugIns/Reader.appex", extension, ["-DSHARE_PROBE", "-fapplication-extension", "-e", "_NSExtensionMain"]
    yield ".", parent, ["-DISOLATION_PROBE"] if isolated else []


def probe_entitlements(identifier, isolated):
    # Use the test team's distinct application IDs. Only the two participating
    # targets declare the test group. No user or production identifiers.
    app_id = "IDROIDAPPS." + identifier
    entitlements = {"application-identifier": app_id, "com.apple.developer.team-identifier": "IDROIDAPPS",
                    "keychain-access-groups": [app_id]}
    if not isolated:
        entitlements["com.apple.security.application-groups"] = ["group.dev.idroid.tests.sharedprobe"]
    return entitlements


def build_group(out, build, isolated=False, *, session=False):
    parts = list(group_parts(build, isolated))
    name = parts[-1][1]["CFBundleName"]
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / "Payload" / (name + ".app")
        for relative, info, flags in parts:  # sign nested code before the containing app
            bundle = app / relative
            bundle.mkdir(parents=True, exist_ok=True)
            (bundle / "Info.plist").write_bytes(plistlib.dumps(info))
            session_flags = ["-DIDROID_SESSION_TEST"] if session and relative == "." else []
            subprocess.run(["xcrun", "--sdk", "iphoneos", "clang", "-arch", "arm64",
                            "-miphoneos-version-min=16.0", "-Wall", "-fobjc-arc", *session_flags, *flags, SRC / "GroupProbe.m",
                            "-framework", "Foundation", "-framework", "UIKit", "-o",
                            bundle / info["CFBundleExecutable"]], check=True)
            entitlements = Path(tmp) / "probe.entitlements"
            entitlements.write_bytes(plistlib.dumps(probe_entitlements(info["CFBundleIdentifier"], isolated)))
            subprocess.run(["codesign", "-f", "-s", "-", "--entitlements", entitlements, bundle], check=True)
        ipa = Path(tmp) / f"{name}-{build}.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / ipa.name).write_bytes(ipa.read_bytes())


def resource_chip(scale):
    """A synthetic 6 × 4 pt PNG test pattern. No application artwork."""
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))
    width, height = 6 * scale, 4 * scale
    header = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    rows = b"".join(b"\0" + bytes((41 * scale, y * 12, 190)) * width for y in range(height))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(rows)) +
            chunk(b"IEND", b""))


def session_resources(catalog, app):
    # Exercise asset-catalog resolution separately from loose bundle PNGs.
    # Source images stay outside Payload so they cannot mask a failed lookup.
    assets = catalog / "ProbeChip.imageset"
    assets.mkdir(parents=True)
    info = {"author": "idroid", "version": 1}
    (catalog / "Contents.json").write_text(json.dumps({"info": info}))
    images = []
    for scale in (1, 2, 3):
        name = f"chip-{scale}.png"
        images.append({"filename": name, "idiom": "universal", "scale": f"{scale}x"})
        (assets / name).write_bytes(resource_chip(scale))
    (assets / "Contents.json").write_text(json.dumps({"info": info, "images": images}))
    (app / "LooseChip@3x.png").write_bytes(resource_chip(3))


def build_developer(out, *, session=False):
    sdk = subprocess.check_output(["xcrun", "--sdk", "iphoneos", "--show-sdk-path"], text=True).strip()
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / "Payload/DevProbe.app"
        app.mkdir(parents=True)
        # The offscreen guest selects its Metal clients by executable
        # name. Keep the independent LaunchProbe test on the CPU path.
        info = developer_metadata(session=session)
        if session:
            catalog = Path(tmp) / "Checks.xcassets"
            session_resources(catalog, app)
            subprocess.run(["xcrun", "--sdk", "iphoneos", "actool", "--platform", "iphoneos",
                            "--minimum-deployment-target", "16.0", "--target-device", "iphone",
                            "--compile", app, catalog], check=True)
            if not (app / "Assets.car").is_file():
                raise RuntimeError("missing developer asset catalog")
        (app / "Info.plist").write_bytes(plistlib.dumps(info))
        session_args = ["-D", "IDROID_SESSION_TEST", SRC / "SessionDocuments.swift",
                        SRC / "SessionTransfer.swift"] if session else []
        subprocess.run(["xcrun", "--sdk", "iphoneos", "swiftc", *session_args, "-parse-as-library", "-swift-version", "5",
                        "-target", "arm64-apple-ios16.0", "-sdk", sdk, "-O", "-module-name", "DevProbe",
                        SRC / "DevProbe.swift", "-Xlinker", "-rpath", "-Xlinker", "/usr/lib/swift",
                        "-o", app / info["CFBundleExecutable"]], check=True)
        ipa = Path(tmp) / "DevProbe.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / ipa.name).write_bytes(ipa.read_bytes())


def build_camera(out, *, session=False):
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / "Payload/CameraProbe.app"
        app.mkdir(parents=True)
        info = camera_metadata(session=session)
        (app / "Info.plist").write_bytes(plistlib.dumps(info))
        session_args = ["-DIDROID_SESSION_TEST"] if session else []
        subprocess.run(["xcrun", "--sdk", "iphoneos", "clang", "-arch", "arm64",
                        "-miphoneos-version-min=16.0", "-Wall", "-fobjc-arc", *session_args, SRC / "CameraProbe.m",
                        "-framework", "UIKit", "-framework", "Foundation", "-framework", "AVFoundation",
                        "-framework", "CoreMedia", "-framework", "CoreVideo", "-framework", "QuartzCore",
                        "-framework", "CoreImage", "-framework", "CoreGraphics",
                        "-o", app / info["CFBundleExecutable"]], check=True)
        ipa = Path(tmp) / "CameraProbe.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / ipa.name).write_bytes(ipa.read_bytes())


def build_ipa(out, build, *, session=False):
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
        session_args = (["-DIDROID_SESSION_TEST", SRC / "SessionStore.m", SRC / "SessionAudio.m",
                         "-framework", "StoreKit", "-framework", "Security", "-framework", "AVFAudio"]
                        if session else [])
        subprocess.run([*cc, "-fobjc-arc", *session_args, SRC / "Probe.m", lib, "-framework", "UIKit", "-framework",
                        "Foundation", "-o", app / "Runner"], check=True)
        ipa = Path(tmp) / "LaunchProbe.ipa"
        subprocess.run(["zip", "-qry", ipa, "Payload"], cwd=tmp, check=True)
        subprocess.run([sys.executable, ROOT / "scripts/ipa-preflight.py", ipa], check=True)
        out.mkdir(parents=True, exist_ok=True)
        (out / f"LaunchProbe-{build}.ipa").write_bytes(ipa.read_bytes())


def build_session(out):
    # Keep both builds in the same cache and give them the same visible
    # tap guards and audio checks. The standalone probes stay local.
    for version in (1, 2):
        build_ipa(out, version, session=True)
        build_group(out, version, session=True)
    build_group(out, 1, isolated=True, session=True)
    build_developer(out, session=True)
    build_camera(out, session=True)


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
            build_group(ROOT / "build/sideload", version)
        build_group(ROOT / "build/sideload", 1, isolated=True)
        build_camera(ROOT / "build/sideload")
        build_developer(ROOT / "build/sideload")
    else:
        try:
            check(json.loads(args.check.read_text(encoding="utf-8")))
        except (ValueError, OSError) as error:
            parser.error(str(error))
        print("Recorded install, relaunch and update each reached 30 seconds and registered two or more taps.")
