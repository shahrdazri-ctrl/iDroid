#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Test the foreground Camera2 bridge. No frames are saved."""
import argparse
import json
import struct
import subprocess
import time


def read_exact(stream, size, what):
    data = stream.read(size)
    if len(data) != size:
        raise EOFError(f"{what} stopped after {len(data)} of {size} bytes")
    return data


def uniform_black(data, n):
    # Sample both luma and chroma. A dark scene alone is inconclusive.
    y = data[0]
    if y not in (0, 16):
        return False
    for i in range(1, 32):
        at = n * i // 32
        uv = n + (at // 4) * 2
        if data[at] != y or data[uv:uv+2] != b'\x80\x80':
            return False
    return True


def receive(stream, command, name, shots, seconds, pause_reader=0):
    pw, ph, sw, sh = struct.unpack("<4I", read_exact(stream, 16, name + " header"))
    for w, h in ((pw, ph), (sw, sh)):
        if min(w, h) < 2 or (w | h) & 1 or w * h > 4096 * 3072:
            raise ValueError(f"{name} announced invalid dimensions {w} × {h}")
    if pause_reader:
        # Do not include the test pause in the observation timeout. The
        # original connection must produce the rest of the frames and burst.
        print(f"{name} pausing reads for {pause_reader} s. Switch away and return now.", flush=True)
        time.sleep(pause_reader)
    previews, previous, stills = 0, None, 0
    start = time.monotonic()
    first, gap, dark = None, 0, 0
    while time.monotonic() - start < seconds + 20:
        kind, timestamp = struct.unpack("<BQ", read_exact(stream, 9, name + " frame tag"))
        if kind not in (0, 1):
            raise ValueError(f"{name} sent unknown frame kind {kind}")
        w, h = (sw, sh) if kind else (pw, ph)
        data = read_exact(stream, w * h * 3 // 2, name + " frame")
        if kind:
            stills += 1
            if previews < 6 or stills > shots:
                raise RuntimeError(f"{name} sent an unrequested still")
        else:
            if previous is None:
                first = timestamp
            elif timestamp <= previous:
                raise ValueError(f"{name} preview timestamp did not advance")
            else:
                gap = max(gap, timestamp - previous)
            previous = timestamp
            previews += 1
            dark = dark + 1 if uniform_black(data, w*h) else 0
            if dark >= 10:
                raise RuntimeError(f"{name} produced uniform black frames. Check Android camera access and lighting.")
            if previews == 6:
                command.write(b"\x01" * shots)
                command.flush()
        if stills == shots and previews >= 10 and time.monotonic() - start >= seconds:
            fps = (previews - 1) * 1e9 / (previous - first)
            print(f"{name} delivered {previews} previews at {pw} × {ph}, {stills} still(s) at {sw} × {sh}, "
                  f"{fps:.1f} FPS over the bridge, longest gap {gap / 1e6:.1f} ms")
            return
    raise RuntimeError(f"{name} delivered {stills}/{shots} stills and {previews} previews")


def check_stream(run_as, name, mode, shots, seconds, pause_reader):
    with subprocess.Popen([*run_as, "toybox", "nc", "-W", "25", "-U", "files/camera.sock"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as link:
        try:
            link.stdin.write(bytes([mode]))
            link.stdin.flush()
            receive(link.stdout, link.stdin, name, shots, seconds, pause_reader)
        finally:
            link.terminate()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", default="dev.shahrdazri.s23lab")
    parser.add_argument("--burst", action="store_true", help="request two stills in one write")
    parser.add_argument("--seconds", type=int, default=0, help="minimum duration per lens")
    parser.add_argument("--rounds", type=int, default=1, help="repeat switching and reopening")
    parser.add_argument("--pause-reader", type=int, default=0, metavar="SECONDS",
                        help="pause after the header to test a stalled consumer (0–21 seconds)")
    args = parser.parse_args()
    if not 0 <= args.pause_reader <= 21:
        parser.error("use 0–21 seconds to stay below the connection timeout")
    if args.seconds < 0 or args.rounds < 1:
        parser.error("use a positive number of rounds and a non-negative duration")
    run_as = ["adb", "shell", "-T", "run-as", args.package]
    inventory = json.loads(subprocess.check_output([*run_as, "cat", "files/camera-capabilities.json"]))
    available = (("Back Camera", 5), ("Front Camera", 7), ("Back Ultra Wide Camera", 6))
    lenses = [(name, mode) for name, mode in available if name in inventory]
    if not lenses:
        parser.error("No YUV camera in the inventory.")
    for _ in range(args.rounds):
        for name, mode in [*lenses, lenses[0]]:
            check_stream(run_as, name, mode, 2 if args.burst else 1, args.seconds, args.pause_reader)


if __name__ == "__main__":
    main()
