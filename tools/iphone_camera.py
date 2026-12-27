# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic camera.sock peer for the disposable ARM64 iPhone session.

Exercise CameraLink's little-endian NV12 stream with an in-memory pattern.
Never open a physical camera, read a sensor or store media.
"""
from collections import Counter
import os
import select
import socket
import struct
import threading
import time


WIDTH, HEIGHT = 640, 480
HD_SIZE = (1920, 1080)


def chart(phase, full_hd=False):
    """Four equal quadrants in NV12. Alternate the two diagonals."""
    width, height = HD_SIZE if full_hd else (WIDTH, HEIGHT)
    green = bytes((84, 64)) * (width // 4)
    purple = bytes((164, 192)) * (width // 4)
    left, right = (green, purple) if phase == 0 else (purple, green)
    return bytes((120,)) * (width * height) + (
        (left + right) * (height // 4) + (right + left) * (height // 4))


def viewfinder_phase(frame):
    """Recognize either orientation of the test chart through the Camera overlay."""
    if not frame:
        return None
    width, height, _, pixels = frame
    if width < 160 or height < 160 or len(pixels) != width * height * 4:
        return None

    def tile(x, y):
        votes = 0
        for i in range(-2, 3):
            for j in range(-2, 3):
                at = 4 * (int(width * (x + .014 * i)) + width * int(height * (y + .014 * j)))
                r, g, b = pixels[at:at + 3]
                if g > max(r, b) + 50:
                    votes += 1
                elif g + 50 < min(r, b):
                    votes -= 1
        return 1 if votes >= 16 else -1 if votes <= -16 else 0

    for top, bottom in ((.31, .58), (.38, .65)):
        tiles = [tile(x, y) for y in (top, bottom) for x in (.3, .7)]
        if tiles == [1, -1, -1, 1]:
            return 0
        if tiles == [-1, 1, 1, -1]:
            return 1
    return None


class Camera:
    def __init__(self, path, full_hd=False, still=False):
        self.path = path
        self.full_hd = full_hd
        self.still = still
        self.frames = Counter()
        self.stills = Counter()
        self.connections = Counter()
        self.sent = set()
        self.stop = threading.Event()
        self.hold_chart = threading.Event()
        self.workers = []

    def __enter__(self):
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            self.server.bind(str(self.path))
        except OSError:
            self.server.close()
            raise
        self.server.listen(4)
        self.server.settimeout(.25)
        self.listener = threading.Thread(target=self.accept, daemon=True)
        self.listener.start()
        return self

    def __exit__(self, *args):
        self.stop.set()
        self.server.close()
        self.listener.join()
        for thread in self.workers:
            thread.join()
        self.path.unlink(missing_ok=True)

    def accept(self):
        while not self.stop.is_set():
            try:
                peer, _ = self.server.accept()
            except TimeoutError:
                continue
            except OSError:
                return
            self.workers = [t for t in self.workers if t.is_alive()]
            if len(self.workers) >= 4:
                peer.close()
                continue
            thread = threading.Thread(target=self.serve, args=(peer,), daemon=True)
            self.workers.append(thread)
            thread.start()

    def serve(self, peer):
        try:
            with peer:
                peer.settimeout(2)
                _, uid, _ = struct.unpack("3i", peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
                if uid != os.getuid():
                    return
                mode = peer.recv(1)
                lens = {b"\x05": "back", b"\x06": "ultra-wide", b"\x07": "front"}.get(mode)
                # Distinguish no request, probing zoom and a preview that
                # disconnects before it reads the first full frame.
                self.connections[lens or ("zoom" if mode == b"\x0a" else "other")] += 1
                if mode == b"\x0a":  # optional zoom handshake, fixed lens
                    peer.sendall(struct.pack("<f", 1.0))
                    peer.settimeout(.25)
                    while not self.stop.is_set():
                        try:
                            if not peer.recv(128):
                                break
                        except TimeoutError:
                            pass
                    return
                if not lens:
                    return
                size = HD_SIZE if self.full_hd else (WIDTH, HEIGHT)
                pictures = chart(0, self.full_hd), chart(1, self.full_hd)
                peer.sendall(struct.pack("<4I", *size, *size))
                count = 0
                controls = bytearray()
                pending = 0
                while not self.stop.is_set():
                    # Match CameraLink's controls. A frame rate or metering
                    # payload can contain bytes that look like shutter commands.
                    if self.still and select.select([peer], [], [], 0)[0]:
                        chunk = peer.recv(128)
                        if not chunk:
                            return
                        controls.extend(chunk)
                        while controls:
                            cmd = controls[0]
                            command_size = 5 if cmd >= 128 else 3 if cmd == 6 else 1
                            if len(controls) < command_size:
                                break
                            if cmd in (1, 3, 4):
                                pending += 1
                            elif cmd not in (2, 5, 6) and cmd < 64:
                                return
                            del controls[:command_size]
                    # Keep at most one picture request outstanding and
                    # never send a still without an explicit request.
                    if pending > 1:
                        return
                    # Keep the stream running behind a first-launch sheet.
                    # Only the synthetic test image stops alternating.
                    phase = 0 if self.hold_chart.is_set() else (count // 10) % 2
                    peer.sendall(struct.pack("<BQ", pending, time.monotonic_ns()))
                    peer.sendall(pictures[phase])
                    if pending:
                        self.stills[lens] += 1
                        pending = 0
                    else:
                        self.frames[lens] += 1
                    self.sent.add(phase)
                    count += 1
                    self.stop.wait(.1)
        except OSError:
            # A stopped or superseded capture session closes its peer.
            return
