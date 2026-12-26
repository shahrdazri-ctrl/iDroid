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
    adb("shell", "uiautomator", "dump", path, timeout=20)
    xml = adb("exec-out", "cat", path)
    root = ET.fromstring(xml)
    return [node for node in root.iter("node") if node.get("package") == PACKAGE]


def start_point(nodes, width, height):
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
    if bounds[0][3] > bounds[1][1] or y2 - y1 < height * .04:
        return None
    return (x1 + x2) // 2, (y1 + y2) // 2


def wait(path, predicate, name):
    for _ in range(6):
        try:
            found = predicate(fields(path))
        except (ET.ParseError, subprocess.SubprocessError):
            found = None
        if found:
            return found
        time.sleep(1)
    raise RuntimeError("Missing " + name + " in the first-run guide")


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
        adb("install", "-t", "build/apk/idroid.apk", timeout=120)
        installed = True
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        print("Production APK installed on x86-64 Android with ARM64 translation")
        for w, h, dpi in ((720, 1544, 320), (1440, 3088, 640), (1080, 2316, 480)):
            adb("shell", "wm", "size", f"{w}x{h}")
            adb("shell", "wm", "density", dpi)
            point = wait(path, lambda nodes: start_point(nodes, w, h), "iPhone 14 and Start button")
            print(f"Welcome screen  {w} x {h} at {dpi} dpi  iPhone 14 visible  Start enabled")
        # Proceed only to the local compatibility report. Do not choose a
        # download, accept a permission or change any device restrictions.
        if point != start_point(fields(path), w, h):
            raise RuntimeError("Welcome screen changed before Start")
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
