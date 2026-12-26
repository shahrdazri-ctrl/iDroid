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


def display_setting(key, target):
    adb("shell", "wm", key, target)
    result = adb("shell", "wm", key)
    values = re.findall(r"^(?:Physical|Override) " + key + r": (\d+(?:x\d+)?)\s*$", result, re.M)
    if not values or values[-1] != str(target):
        effective = values[-1] if values else "unknown"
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


def main():
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("ANDROID_SERIAL") != "emulator-5588":
        raise SystemExit("Run this check in the manual APK workflow on a fresh emulator")
    if adb("shell", "getprop", "ro.kernel.qemu") != "1":
        raise SystemExit("Expected a disposable emulator")
    abis = adb("shell", "getprop", "ro.product.cpu.abilist64").split(",")
    if "arm64-v8a" not in abis:
        print("ARM64 translation unavailable on this system image. Production launch untested.")
        return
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
        adb("install", "-t", "build/apk/idroid.apk", timeout=120)
        installed = True
        print("Production APK installed on x86-64 Android with ARM64 translation")
        check_link_filters()
        for w, h, dpi in ((720, 1544, 320), (1440, 3088, 640), (1080, 2316, 480)):
            # Don't launch in the transitory tablet configuration between
            # applying the display size and its density.
            adb("shell", "am", "force-stop", PACKAGE)
            display_setting("size", f"{w}x{h}")
            display_setting("density", dpi)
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
    finally:
        adb("shell", "rm", "-f", path)
        if installed:
            adb("uninstall", PACKAGE)


if __name__ == "__main__":
    main()
