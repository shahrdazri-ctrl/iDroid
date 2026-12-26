#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Test the built APK up to its device checks on the workflow's disposable AVD."""
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.shahrdazri.s23lab"
ACTIVITY = PACKAGE + "/dev.idroid.panel.MainActivity"


def adb(*args, timeout=45):
    result = subprocess.run(["adb", "-s", os.environ["ANDROID_SERIAL"], *map(str, args)],
                            check=True, stdout=subprocess.PIPE, timeout=timeout)
    return result.stdout.decode("utf-8", errors="replace").strip()


def fields(path):
    # uiautomator can exit with success after an idle timeout. Never re-use
    # coordinates from an earlier frame if it didn't write a new hierarchy.
    adb("shell", "truncate", "-s", "0", path)
    adb("shell", "uiautomator", "dump", path, timeout=20)
    xml = adb("exec-out", "cat", path)
    root = ET.fromstring(xml)
    return list(root.iter("node"))


def panel(nodes):
    return [node for node in nodes if node.get("package") == PACKAGE]


def summary(nodes):
    # Only predefined markers and counts. No screenshot, XML or logcat
    # leaves the disposable image as a build artifact.
    app = panel(nodes)
    state = [f"nodes={len(nodes)}", f"panel={len(app)}"]
    for package in ("com.android.systemui", "android", "com.google.android.apps.nexuslauncher"):
        if any(n.get("package") == package for n in nodes):
            state.append(package)
    system = [n for n in nodes if n.get("package") == "android"]
    for role in ("aerr_wait", "aerr_close", "aerr_restart", "aerr_report", "button1", "button2", "alertTitle"):
        if any(n.get("resource-id") == "android:id/" + role for n in system):
            state.append(role)
    # Identify only shared Android errors and the known test subjects. No
    # button on a system dialog is ever pressed by this test.
    labels = " ".join(n.get("text", "") for n in system).lower()
    for text, tag in (("isn't responding", "not-responding"), ("isn’t responding", "not-responding"),
                      ("keeps stopping", "crash-loop"), ("s23 lab", "s23-lab"),
                      ("system ui", "system-ui"), ("pixel launcher", "launcher"),
                      ("process system", "system-process"), ("permission", "permission")):
        if text in labels and tag not in state:
            state.append(tag)
    for n in app:
        label = n.get("text", "")
        if label.lower() in ("start", "this device", "processor", "linux kernel") or label.startswith("iPhone 14 · "):
            label = "phone" if label.startswith("iPhone") else label.lower()
        elif ", iPhone 14 · " in n.get("content-desc", ""):
            label = "phone-row"
        else:
            continue
        bounds = n.get("bounds", "")
        if re.fullmatch(r"(?:\[\d+,\d+\]){2}", bounds):
            state.append(f"{label}={bounds}")
    return " ".join(state)


def android_failures(events):
    """Identify Android crashes and ANRs without retaining messages or stack traces."""
    counts = {}
    for line in events.splitlines():
        match = re.search(r"\b(am_anr|am_crash)\b[^\[]*\[\d+,\d+,([^,\]]+),", line)
        if not match:
            continue
        app = match[2].split(":")[0]
        role = {PACKAGE: "panel", "system_server": "system", "com.android.systemui": "system-ui",
                "com.google.android.apps.nexuslauncher": "launcher"}.get(app, "other")
        key = role + "-" + match[1]
        counts[key] = counts.get(key, 0) + 1
    return " ".join(f"{key}={counts[key]}" for key in sorted(counts)) or "no recorded crash or ANR"


def start_point(nodes, width, height):
    # The guide groups its version and model under a single accessible
    # description. Some Android builds omit the child TextViews entirely.
    rows = [n for n in nodes if n.get("content-desc", "").startswith("iOS ") and
            ", iPhone 14 · " in n.get("content-desc", "")]
    if rows:
        devices = [n for n in rows if n.get("selected") == "true"]
    else:
        devices = [n for n in nodes if n.get("text", "").startswith("iPhone 14 · ")]
    buttons = [n for n in nodes if n.get("text", "").lower() == "start" and
               n.get("class") == "android.widget.Button" and n.get("clickable") == n.get("enabled") == "true"]
    if len(devices) != 1 or len(buttons) != 1:
        return None
    bounds = []
    for node in (devices[0], buttons[0]):
        match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if not match:
            return None
        x1, y1, x2, y2 = map(int, match.groups())
        if not (0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height):
            return None
        bounds.append((x1, y1, x2, y2))
    # Size and density generate separate layout passes. A complete older
    # frame can fit *inside* a larger target, but Start belongs at the end
    # of the bottom bar at the current scale.
    if (bounds[0][3] > bounds[1][1] or x2 < width * .8 or y2 < height * .8 or
            not height * .04 <= y2 - y1 <= height * .12):
        return None
    return (x1 + x2) // 2, (y1 + y2) // 2


def wait(path, predicate, name, stable=False):
    state = "no frame"
    previous = None
    for _ in range(9):
        try:
            frame = fields(path)
            state = summary(frame)
            found = predicate(panel(frame))
        except (ET.ParseError, subprocess.SubprocessError) as exc:
            state = type(exc).__name__
            found = None
        if found and (not stable or found == previous):
            return found
        previous = found
        time.sleep(1)
    raise RuntimeError(f"Missing {name} in the first-run guide ({state})")


def display_steps():
    # Begin at the 1440 x 3088 / 640 dpi physical panel of the test AVD.
    # Step through FHD+ between both extremes. Apply density first when
    # shrinking so no intermediate layout is a tablet or narrower than
    # 360 dp. Keep the final device check on the S23 Lab default.
    previous = 640
    for w, h, dpi in ((1440, 3088, 640), (1080, 2316, 480), (720, 1544, 320), (1080, 2316, 480)):
        settings = (("size", f"{w}x{h}"), ("density", dpi))
        yield w, h, dpi, settings[::-1] if dpi < previous else settings
        previous = dpi


def effective_display_setting(key):
    result = adb("shell", "wm", key)
    values = re.findall(r"^(?:Physical|Override) " + key + r": (\d+(?:x\d+)?)\s*$", result, re.M)
    return values[-1] if values else "unknown"


def display_setting(key, target):
    # Changing display size and density can restart System UI. Do not
    # request a new display configuration to check an existing one.
    if effective_display_setting(key) == str(target):
        return
    adb("shell", "wm", key, target)
    effective = effective_display_setting(key)
    if effective != str(target):
        raise RuntimeError(f"Emulator {key} is {effective}, requested {target}")


def check_link_filters():
    # Ask only which S23 Lab component is eligible. Never start a browser,
    # resolve a real invitation or change the user's preferred link handler.
    expected = PACKAGE + "/dev.idroid.panel.SendActivity"
    for target, match in (
            ("https://apps.apple.com/app/id899247664", True),
            ("https://apps.apple.com/us/app/garageband/id408709785", True),
            ("https://testflight.apple.com/join/ABcd0123", True),
            ("https://apps.apple.com/", False),
            ("https://apps.apple.com/account", False),
            ("https://testflight.apple.com/app/id899247664", False),
            ("https://apps.apple.com/join/ABcd0123", False),
            ("https://account.apple.com/account", False),
            ("http://testflight.apple.com/join/ABcd0123", False)):
        lines = adb("shell", "cmd", "package", "query-activities", "--components",
                    "-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE",
                    "-d", target, "-p", PACKAGE).splitlines()
        resolved = [line.strip() for line in lines if line.strip().startswith(PACKAGE + "/")]
        if resolved != ([expected] if match else []):
            raise RuntimeError("Unexpected installed App Store or TestFlight link routing")
    print("Verified App Store and TestFlight browser filters on the installed APK")


def installed_version():
    report = adb("shell", "dumpsys", "package", PACKAGE)
    codes = set(re.findall(r"^\s*versionCode=(\d+)\b", report, re.MULTILINE))
    if len(codes) != 1:
        raise RuntimeError("Expected one installed version of the test package")
    return int(codes.pop())


def check_upgrade():
    """Only on a clean disposable AVD with the same-job fixture installed."""
    if installed_version() != 1:
        raise RuntimeError("Expected the lower-version test build")
    private = ("shell", "run-as", PACKAGE)
    uid = adb(*private, "id", "-u")
    if not uid.isdecimal() or int(uid) < 10000:
        raise RuntimeError("No private Android app UID")
    marker = "files/upgrade-test"
    adb(*private, "mkdir", "-p", "files")
    adb(*private, "touch", marker)
    inode = adb(*private, "stat", "-c", "%i", marker)
    if not inode.isdecimal() or int(inode) == 0:
        raise RuntimeError("Could not identify the app's private test file")
    adb("install", "--no-incremental", "-r", "-t", "build/apk/idroid.apk", timeout=120)
    if installed_version() <= 1 or adb(*private, "id", "-u") != uid:
        raise RuntimeError("Expected a higher version under the same Android app UID")
    # A fresh install may reuse a UID. The file must survive as well.
    if adb(*private, "stat", "-c", "%i", marker) != inode:
        raise RuntimeError("The private file changed during the Android upgrade")
    print("Passed Android upgrade with private file and app UID intact")


def main():
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("ANDROID_SERIAL") != "emulator-5588":
        raise SystemExit("Run this check in the manual APK workflow on a fresh emulator")
    if adb("shell", "getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Expected a disposable emulator")
    abis = adb("shell", "getprop", "ro.product.cpu.abilist64").split(",")
    if "arm64-v8a" not in abis:
        raise SystemExit("ARM64 translation unavailable on this system image. Production launch untested.")
    if adb("shell", "pm", "list", "packages", PACKAGE):
        raise SystemExit("Expected a clean test image")
    path = adb("shell", "mktemp", "/data/local/tmp/setup-XXXXXXXX")
    if not re.fullmatch(r"/data/local/tmp/setup-[A-Za-z0-9]+", path):
        raise SystemExit("No private temporary UI file")
    installed = False
    try:
        # Keep the system's first full-screen tutorial off the guide on
        # this fresh AVD. Leave all app permissions at their defaults.
        adb("shell", "settings", "put", "secure", "immersive_mode_confirmations", "confirmed")
        adb("shell", "svc", "power", "stayon", "true")
        # Avoid first-launch page faults against the AVD's incremental
        # install server during display reconfiguration.
        fixture = os.path.join(os.environ["RUNNER_TEMP"], "upgrade-fixture.apk")
        adb("install", "--no-incremental", "-t", fixture, timeout=120)
        installed = True
        check_upgrade()
        print("Production APK installed on x86-64 Android with ARM64 translation")
        check_link_filters()
        for w, h, dpi, steps in display_steps():
            print(f"Checking Android layout  {w} x {h} at {dpi} dpi", flush=True)
            adb("shell", "am", "force-stop", PACKAGE)
            for key, setting in steps:
                display_setting(key, setting)
            launch = adb("shell", "am", "start", "-W", "-n", ACTIVITY)
            if "Status: ok" not in launch.splitlines():
                raise RuntimeError("Android did not start MainActivity")
            point = wait(path, lambda nodes: start_point(nodes, w, h), "iPhone 14 and Start button", stable=True)
            print(f"Welcome screen  {w} x {h} at {dpi} dpi  iPhone 14 visible  Start enabled")
        # Proceed only to the local compatibility report. Do not choose a
        # download, accept a permission or change any device restrictions.
        adb("shell", "input", "tap", *point)
        wait(path, lambda nodes: {"This device", "Processor", "Linux kernel"} <=
             {node.get("text") for node in nodes}, "processor and kernel checks")
        print("Device checks displayed. No iOS image requested.")
    except (RuntimeError, subprocess.SubprocessError):
        try:
            events = adb("logcat", "-d", "-b", "events", "-v", "brief", "-t", "2000",
                         "am_crash:I", "am_anr:I", "*:S", timeout=10)
            print("Android error counters", android_failures(events), flush=True)
        except subprocess.SubprocessError:
            print("Android error counters unavailable", flush=True)
        raise
    finally:
        adb("shell", "rm", "-f", path)
        if installed:
            adb("uninstall", PACKAGE)


if __name__ == "__main__":
    main()
