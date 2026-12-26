#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the iPhone launch services on a fresh, disposable ARM64 CI root.

No account, user input, purchases, downloads or screenshots. The only direct
network requests made by the test are the panel's four public HTTPS checks.
Only activity for named processes, frame counts and fixed result codes leaves
this process. The guest may do its normal network setup during boot.
"""
import os
from pathlib import Path
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import panel

WATCH = frozenset(("launchd", "SpringBoard", "backboardd", "configd", "idroid-dns",
                   "idroid-installd", "lsd", "Preferences", "AppStore", "accountsd",
                   "akd", "appleaccountd", "amsaccountsd", "appstored", "itunesstored"))
STATUS = {"+": "ok", "-": "unavailable", "?": "unknown", "H": "HTTP error",
          "R": "redirect", "D": "DNS error", "N": "offline", "T": "timeout", "S": "TLS error"}


def processes(kernel):
    names = set()
    for entry in Path("/proc").iterdir():
        if not entry.name.isdecimal():
            continue
        try:
            if os.readlink(entry / "exe") != str(kernel):
                continue
            name = (entry / "comm").read_text().strip()
            if name in WATCH:
                names.add(name)
        except (OSError, UnicodeError):
            continue
    return names


def command(directory, value):
    if value not in (b"P", b"I", b"K"):
        raise ValueError("unexpected session action")
    fd = os.open(directory / "quick-actions.fifo", os.O_NONBLOCK | os.O_WRONLY | os.O_NOFOLLOW)
    try:
        if not stat.S_ISFIFO(os.fstat(fd).st_mode) or os.write(fd, value) != 1:
            raise RuntimeError("quick action unavailable")
    finally:
        os.close(fd)


def report(data):
    if len(data) != 8 or data[0] != ord("A"):
        raise RuntimeError("incomplete service report")
    result = data[1:].decode("ascii", errors="replace")
    if any(c not in "+-?" for c in result[:3]) or any(c not in "+-HRDNTS" for c in result[3:]):
        raise RuntimeError("unknown service report")
    for key, code in zip(("sign-in helper", "App Store registration", "TestFlight registration",
                          "account.apple.com", "apps.apple.com", "testflight.apple.com", "www.icloud.com"), result):
        print(f"{key}  {STATUS[code]}")
    return result


def wait_for(proc, seconds, condition):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        if proc.poll() is not None:
            raise RuntimeError(f"iPhone boot stopped with status {proc.returncode}")
        if condition():
            return True
        time.sleep(0.5)
    return False


def launch(proc, kernel, frames, name, action):
    before = frames.count
    already = name in processes(kernel)
    command(kernel.parent, action)
    active = wait_for(proc, 45, lambda: name in processes(kernel) and frames.count > before)
    if active:
        time.sleep(5)
        active = name in processes(kernel) and not frames.closed
    print(f"{name}  pre-existing={already}  running={active}  new panel frames={frames.count - before}")
    return active


def inspect(proc, kernel, sock, address):
    home = kernel.parent
    ready = home / "root/private/var/idroid/home-ready"
    if not wait_for(proc, 30, address.is_socket):
        raise RuntimeError("no private panel socket")
    sock.connect(str(address))
    frames = panel.Frames(sock)
    frames.start()
    if not wait_for(proc, 300, lambda: ready.is_file() and frames.count > 0):
        print(f"Home notification={ready.is_file()}  frames={frames.count}  link closed={frames.closed}")
        raise RuntimeError("no interactive Home Screen")
    print(f"Home Screen ready  frames={frames.count}")
    if frames.on is False:
        for down in (1, 0):
            sock.sendall(struct.pack("<5I", panel.KEY, 0x0C, 0x30, down, 0))
            time.sleep(0.1)
        if not wait_for(proc, 10, lambda: frames.on):
            raise RuntimeError("display asleep")
    check = home / "network-check.report"
    fd = os.open(check, os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_RDONLY, 0o600)
    try:
        command(home, b"K")
        wait_for(proc, 30, lambda: os.fstat(fd).st_size >= 8)
        data = os.read(fd, 9)
    finally:
        os.close(fd)
        check.unlink()
    account = launch(proc, kernel, frames, "Preferences", b"P")
    store = launch(proc, kernel, frames, "AppStore", b"I")
    outcome = report(data)
    # TestFlight is a separate download and should be absent from a clean root.
    # A response from a public page is not an authorization check.
    if not account or not store or outcome[:2] != "++":
        raise RuntimeError("a guest prerequisite or application startup failed")
    if any(c not in "+R" for c in outcome[3:5]):
        raise RuntimeError("account or store HTTPS unavailable from this guest")


def main():
    if (os.getenv("GITHUB_EVENT_NAME") != "workflow_dispatch" or os.getenv("IDROID_TARGET") != "local"
            or os.getenv("RUNNER_OS") != "Linux" or os.getenv("RUNNER_ARCH") != "ARM64"):
        sys.exit("Use the manual iPhone session check on a disposable ARM64 runner.")
    home = Path(os.environ["IDROID_LOCAL_DIR"]).resolve()
    kernel = home / "ikernel"
    root = home / "root"
    if (root / "private/var/idroid/home-ready").exists() or processes(kernel):
        sys.exit("Expected a fresh, stopped CI root.")
    with tempfile.TemporaryDirectory() as work, socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
        address = Path(work) / "panel"
        args = [str(kernel), "--root", str(root), "--panel-port", "0", "--panel-socket",
                str(address), "--phone-display", "1080x2316@3", "/sbin/launchd"]
        proc = subprocess.Popen(args, cwd=home, start_new_session=True, stdin=subprocess.DEVNULL,
                                env={"PATH": os.defpath, "HOME": work, "TMPDIR": work, "LC_ALL": "C"},
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            inspect(proc, kernel, sock, address)
        finally:
            print("Guest processes observed at exit", *sorted(processes(kernel)))
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(4)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


if __name__ == "__main__":
    main()
