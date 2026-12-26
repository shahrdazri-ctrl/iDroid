#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the iPhone launch services on a fresh, disposable ARM64 CI root.

No account, purchases, downloads from the store or screenshots. Exercise the
panel's public HTTPS checks, Settings, App Store, account creation page and
public TestFlight listing. Only the locally built LaunchProbe gets touch input.
Report named processes, frame counts and fixed results, never screen contents.
"""
import json
import os
from pathlib import Path
import re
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
                   "akd", "appleaccountd", "amsaccountsd", "appstored", "itunesstored",
                   "MobileSafari", "Runner"))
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
    if value not in (b"P", b"I", b"K", b"U", b"T"):
        raise ValueError("unexpected session action")
    signal_fifo(directory / "quick-actions.fifo", value)


def signal_fifo(path, value):
    fd = os.open(path, os.O_NONBLOCK | os.O_WRONLY | os.O_NOFOLLOW)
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


def network_evidence(directory):
    def read(name, expected):
        try:
            with (directory / name).open("rb") as f:
                codes = f.read(expected + 1).decode("ascii", errors="replace")
        except FileNotFoundError:
            return "?" * expected
        return codes if len(codes) == expected else "?" * expected

    paths = read("session-path", 7)
    listing = read("session-catalog", 1)
    for title, code in zip(("Network path", "IPv4", "IPv6", "Resolver", "Reachability default",
                            "Reachability account", "Reachability store", "TestFlight public metadata"),
                           paths + listing):
        print(f"{title}  {STATUS.get(code, 'connection required' if code == 'C' else 'unknown')}")
    return paths[0] == '+' and paths[3:] == '++++' and listing == '+'


def wait_for(proc, seconds, condition):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        if proc.poll() is not None:
            raise RuntimeError(f"iPhone boot stopped with status {proc.returncode}")
        if condition():
            return True
        time.sleep(0.5)
    return False


def foreground(kernel, target):
    marker = kernel.parent / "root/private/var/idroid/session-front"
    try:
        with marker.open("rb") as stream:
            return stream.read(2) == target
    except FileNotFoundError:
        return False


def screen_flags(action, text):
    """Coarse English UI evidence for the disposable en-US root. Never return OCR text."""
    words = " " + " ".join(re.findall(r"[a-z0-9]+", text.lower())) + " "
    flags = []
    if any(s in words for s in (" cannot connect ", " unable to connect ", " not connected ",
                                " connection failed ", " cannot load ", " no internet ", " offline ",
                                " cannot open the page ", " could not connect ", " could not load ")):
        flags.append("connection-error")
    if " retry " in words or " try again " in words:
        flags.append("retry")
    if " unable to sign in " in words or " verification failed " in words:
        flags.append("sign-in-error")
    if action in (b"P", b"U"):
        if " apple account " in words or " apple id " in words:
            flags.append("account")
        if any(s in words for s in (" sign in ", " sign into ", " email or phone ", " another apple device ")):
            flags.append("sign-in")
        if " create " in words and any(s in words for s in (" last name ", " first name ", " birthday ", " date of birth ")):
            flags.append("sign-up-form")
    if action in (b"I", b"T"):
        if " app store " in words and (" continue " in words or " welcome " in words):
            flags.append("store-intro")
        if sum(s in words for s in (" today ", " games ", " apps ", " arcade ", " search ")) >= 3:
            flags.append("store-tabs")
        if " testflight " in words or " test flight " in words:
            flags.append("testflight-title")
        if " get " in words:
            flags.append("get-button-text")
        if any(s in words for s in (" developer ", " age rating ", " reviews ", " ratings ", " preview ")):
            flags.append("product-details")
    if action == b"L":
        if " launchprobe " in words or " launch probe " in words:
            flags.append("probe-title")
        if " tap to verify " in words or " late tap " in words or " taps " in words:
            flags.append("probe-view")
        if any(s in words for s in (" developer mode ", " untrusted ", " integrity ", " unable to verify ")):
            flags.append("verification-alert")
        if any(s in words for s in (" could not be opened ", " unable to open ", " unable to install ")):
            flags.append("open-error")
    return tuple(flags)


def panel_flags(action, frame):
    if not frame:
        return ("no-frame",)
    width, height, _, rgba = frame
    if width * height * 4 != len(rgba) or not 0 < len(rgba) <= panel.MAX_FRAME_BYTES:
        return ("invalid-frame",)
    # The green channel preserves contrast for black, white and system blue.
    # PGM over stdin avoids creating a screenshot or an OCR output file.
    pixels = f"P5\n{width} {height}\n255\n".encode("ascii") + rgba[1::4]
    try:
        task = subprocess.run(["tesseract", "stdin", "stdout", "-l", "eng", "--psm", "11", "--dpi", "240"],
                              input=pixels, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10,
                              env={"PATH": os.defpath, "OMP_THREAD_LIMIT": "1", "LC_ALL": "C"})
    except (OSError, subprocess.TimeoutExpired):
        return ("ocr-unavailable",)
    if task.returncode:
        return ("ocr-error",)
    return screen_flags(action, task.stdout.decode("utf-8", errors="ignore"))


def launch(proc, kernel, frames, name, action):
    before = frames.count
    already = name in processes(kernel)
    command(kernel.parent, action)
    target = b"I" if action == b"T" else action
    active = wait_for(proc, 45, lambda: foreground(kernel, target) and name in processes(kernel)
                      and frames.count > before)
    if active:
        time.sleep(5)
    running = name in processes(kernel)
    front = foreground(kernel, target)
    print(f"{name}  pre-existing={already}  running={running}  foreground={front}  new panel frames={frames.count - before}")
    flags = panel_flags(action, frames.last)
    print(f"{name}  visible markers", *(flags or ("none-recognized",)))
    return active and running and front and not frames.closed


def stage_probe(home):
    name = subprocess.check_output([
        "java", "-Xcheck:jni", "-Djava.library.path=build/session-tools", "-cp", "build/session-tools",
        "dev.idroid.panel.StageLaunchProbe", str(home), "build/guest/LaunchProbe-1.ipa",
    ], text=True).strip()
    if not re.fullmatch(r"[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f-]{36}", name):
        raise RuntimeError("invalid probe staging receipt")
    return name


def probe_record(mobile):
    data = mobile / "Containers/Data/Application"
    for trial in data.glob("*/Documents/LaunchTrials.json"):
        if trial.is_symlink() or not trial.is_file() or trial.stat().st_size > 4096:
            continue
        try:
            runs = json.loads(trial.read_bytes())
        except (OSError, ValueError):
            continue
        if isinstance(runs, list) and len(runs) == 1 and isinstance(runs[0], dict) and runs[0].get("build") == 1:
            return runs[0]
    return {}


def sideload(proc, kernel, sock, frames, job):
    var = kernel.parent / "root/private/var"
    inbox = var / "mobile/Media/iDroidInbox"
    (inbox / (job + ".part")).rename(inbox / job)
    signal_fifo(inbox / ".wake", b"\n")
    receipt = inbox / ".results" / job
    def installed():
        try:
            with receipt.open("rb") as f:
                result = f.read(128)
        except FileNotFoundError:
            return False
        if result.partition(b"\n")[0] in (b"failed", b"invalid", b"restored", b"recovery"):
            raise RuntimeError("guest installer rejected LaunchProbe")
        return result == b"installed\ndev.idroid.tests.launch"
    if not wait_for(proc, 60, installed):
        raise RuntimeError("no LaunchProbe installation receipt")
    print("LaunchProbe  installed through the iOS inbox")
    apps = list((var / "containers/Bundle/Application").glob("*/LaunchProbe.app"))
    if len(apps) != 1:
        raise RuntimeError("expected one installed LaunchProbe")
    framework = apps[0] / "Frameworks/Current.dylib"
    print(f"LaunchProbe  executable={(apps[0] / 'Runner').is_file()}  "
          f"framework={framework.is_file()}  relative link={framework.is_symlink()}")
    # Give SpringBoard its normal Home transition after a store product sheet.
    for down in (1, 0):
        sock.sendall(struct.pack("<5I", panel.KEY, 0x0C, 0x40, down, 0))
        time.sleep(0.08)
    wait_for(proc, 6, lambda: foreground(kernel, b"-"))
    time.sleep(1)
    before = frames.count
    request = var / "idroid/session-probe"
    request.touch(exist_ok=False)
    mobile = var / "mobile"
    seen = set()
    def shown():
        if "Runner" in processes(kernel):
            seen.add("process")
        if foreground(kernel, b"L"):
            seen.add("foreground")
        if probe_record(mobile):
            seen.add("view")
        return len(seen) == 3 and frames.count > before
    displayed = wait_for(proc, 45, shown)
    status = var / "idroid/session-launch"
    response = status.read_bytes() if status.is_file() and status.stat().st_size == 2 else b"??"
    print(f"LaunchProbe  consumed={not request.exists()}  registered={response[:1] == b'+'}  "
          f"launch accepted={response[1:] == b'+'}  frames={frames.count - before}", *sorted(seen))
    print("LaunchProbe  visible markers", *(panel_flags(b"L", frames.last) or ("none-recognized",)))
    if not displayed:
        raise RuntimeError("LaunchProbe did not display its first view")
    for late in (False, True):
        if late and not wait_for(proc, 45, lambda: probe_record(mobile).get("seconds", 0) >= 30):
            raise RuntimeError("LaunchProbe lifecycle timer stalled")
        time.sleep(1)
        if not foreground(kernel, b"L") or "Runner" not in processes(kernel) or frames.closed:
            raise RuntimeError("LaunchProbe is no longer in front")
        panel.touch(sock, 0, 0.5, 0.5)
        time.sleep(0.08)
        panel.touch(sock, 2, 0.5, 0.5)
        if not wait_for(proc, 8, lambda: probe_record(mobile).get("taps", 0) >= (2 if late else 1)):
            raise RuntimeError("LaunchProbe did not receive a tap")
    if probe_record(mobile).get("lateTap") is not True:
        raise RuntimeError("LaunchProbe did not confirm its late tap")
    print("LaunchProbe  displayed, recorded two taps, persisted data and stayed responsive after 30 seconds")


def inspect(proc, kernel, sock, address, job):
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
    signup = launch(proc, kernel, frames, "MobileSafari", b"U")
    print("Requesting the TestFlight listing on a fresh iPhone")
    listing = launch(proc, kernel, frames, "AppStore", b"T")
    reachable = network_evidence(ready.parent)
    sideload(proc, kernel, sock, frames, job)
    # TestFlight is a separate download and should be absent from a clean root.
    # A response from a public page is not an authorization check.
    if not account or not store or not signup or not listing or outcome[:2] != "++":
        raise RuntimeError("a guest prerequisite or application startup failed")
    if any(c not in "+R" for c in outcome[3:5]):
        raise RuntimeError("account or store HTTPS unavailable from this guest")
    if not reachable:
        raise RuntimeError("guest reachability or public TestFlight lookup failed")


def main():
    if (os.getenv("GITHUB_EVENT_NAME") != "workflow_dispatch" or os.getenv("IDROID_TARGET") != "local"
            or os.getenv("RUNNER_OS") != "Linux" or os.getenv("RUNNER_ARCH") != "ARM64"):
        sys.exit("Use the manual iPhone session check on a disposable ARM64 runner.")
    home = Path(os.environ["IDROID_LOCAL_DIR"]).resolve()
    kernel = home / "ikernel"
    root = home / "root"
    if (root / "private/var/idroid/home-ready").exists() or processes(kernel):
        sys.exit("Expected a fresh, stopped CI root.")
    job = stage_probe(home)
    with tempfile.TemporaryDirectory() as work, socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
        address = Path(work) / "panel"
        args = [str(kernel), "--root", str(root), "--panel-port", "0", "--panel-socket",
                str(address), "--phone-display", "1080x2316@3", "/sbin/launchd"]
        events = Path(work) / "events"
        with events.open("xb") as log:
            proc = subprocess.Popen(args, cwd=home, start_new_session=True, stdin=subprocess.DEVNULL,
                                    env={"PATH": os.defpath, "HOME": work, "TMPDIR": work, "LC_ALL": "C"},
                                    stdout=subprocess.DEVNULL, stderr=log)
        try:
            inspect(proc, kernel, sock, address, job)
        finally:
            print("Guest processes observed at exit", *sorted(processes(kernel)))
            subprocess.run(["java", "-cp", "build/session-tools", "dev.idroid.panel.StageLaunchProbe",
                            "--events", str(events)], check=False)
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(4)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


if __name__ == "__main__":
    main()
