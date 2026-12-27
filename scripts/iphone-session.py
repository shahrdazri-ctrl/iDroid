#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the iPhone launch services on a fresh, disposable ARM64 CI root.

No account, purchases or screenshots. Exercise the
panel's public HTTPS checks, Settings, App Store, account creation page and
public TestFlight and GarageBand listings. Touch only known navigation rows in
signed-out Settings, an informational store welcome page and the local LaunchProbe.
The manual store check may decline personalization, retry catalog loading,
select one other category and press Apple's free TestFlight Get button.
The independent camera test may allow only
CameraProbe's synthetic video pattern on the disposable Linux guest.
Never enter text, accept terms, approve downloads or make purchases.
Report fixed results, never screen contents.
"""
import contextlib
from collections import Counter
import json
import math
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
import iphone_camera
import iphone_finder
import iphone_route
import iphone_services
import iphone_store
import iphone_trials
from iphone_trials import trial_record as probe_record

WATCH = frozenset(("launchd", "SpringBoard", "backboardd", "configd", "idroid-dns",
                   "idroid-installd", "lsd", "Preferences", "AppStore", "accountsd",
                   "akd", "appleaccountd", "amsaccountsd", "appstored", "itunesstored", "devicecheckd",
                   "jetpackassetd", "amsengagementd", "apsd", "storekitd", "trustd", "nsurlsessiond",
                   "fairplayd", "fairplayd.H2", "locationd",
                   "CommCenter", "adprivacyd", "symptomsd",
                   "MobileSafari", "Runner", "DevRunner", "cameracaptured", "Camera", "Files", "TestFlight",
                   "DocumentsApp", "fileproviderd", "PhotosFileProvi", "com.apple.Docum", "AppFinder"))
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
    if value not in (b"P", b"I", b"K", b"Y", b"Z", b"U", b"T", b"M", b"G", b"H", b"O"):
        raise ValueError("unexpected session action")
    # Exercise the Android share-link format using GarageBand's public
    # product number. The guest receives no user-supplied URL or receipt.
    if value == b"G":
        value = b"[s408709785]"
    signal_fifo(directory / "quick-actions.fifo", value)


def signal_fifo(path, value):
    fd = os.open(path, os.O_NONBLOCK | os.O_WRONLY | os.O_NOFOLLOW)
    try:
        if not stat.S_ISFIFO(os.fstat(fd).st_mode) or os.write(fd, value) != len(value):
            raise RuntimeError("quick action unavailable")
    finally:
        os.close(fd)


def report(data):
    if data.startswith(b"IXAS"):
        if len(data) != 29 or not re.fullmatch(rb"[+DST-]{8}[+?-]{2}", data[19:]):
            raise RuntimeError("invalid store or hardware report")
        for label, code in zip(("model and board", "hardware and service paths"), data[27:].decode("ascii")):
            print(f"Local iPhone  {label}  {STATUS[code]}")
        content_transport(data[23:27], "Store diagnostic")
        data = b"IXAC" + data[4:23]
    if data.startswith(b"IXAC"):
        if len(data) != 23 or not re.fullmatch(rb"[+DST-]{4}", data[19:]):
            raise RuntimeError("invalid sign-in transport report")
        account_transport(data[19:])
        data = b"V" + data[4:19]
    if len(data) != 16 or data[0] != ord("V"):
        raise RuntimeError("incomplete service report")
    result = data[1:].decode("ascii", errors="replace")
    if not re.fullmatch(r"[+-][+?-]{2}[+HDNRST-]{5}[+?-]{4}[+?C-]{3}", result):
        raise RuntimeError("unknown service report")
    for key, code in zip(("sign-in helper", "App Store registration", "TestFlight registration",
                          "account.apple.com", "apps.apple.com", "testflight.apple.com", "www.icloud.com"), result):
        print(f"{key}  {STATUS[code]}")
    return result


def network_evidence(result):
    paths, listing = result[8:], result[7]
    for title, code in zip(("Network path", "IPv4", "IPv6", "Resolver", "Reachability default",
                            "Reachability account", "Reachability store", "TestFlight public metadata"),
                           paths + listing):
        print(f"{title}  {STATUS.get(code, 'connection required' if code == 'C' else 'unknown')}")
    return paths[0] == '+' and paths[3:] == '++++' and listing == '+'


def session_flags(path, pattern):
    if path.is_file() and not path.is_symlink():
        try:
            with path.open("rb") as stream:
                raw = stream.read(5)
            if re.fullmatch(pattern, raw):
                return raw
        except OSError:
            pass
    return b"????"


def service_registration(home):
    state = home / "root/private/var/idroid"
    result = session_flags(state / "session-service", rb"[+-]{4}")
    for key, code in zip(("IPv4", "IPv6", "DNS", "global DNS"), result.decode("ascii")):
        print(f"configd  {key}  {STATUS[code]}")
    primary = session_flags(state / "session-primary", rb"[+-]{4}")
    route = session_flags(state / "session-transport", rb"[+-]{4}")
    print("Guest network  installer path", route_summary(route.decode("ascii")))
    for i, family in enumerate(("IPv4", "IPv6")):
        print(f"configd  {family} primary interface  {STATUS[chr(primary[2*i])]}  "
              f"service  {STATUS[chr(primary[2*i+1])]}")
    return b"+" in result[:2] and result[2:3] == b"+"


def route_summary(flags):
    labels = ("satisfied", "Ethernet", "Wi-Fi", "cellular", "DNS", "IPv4", "IPv6", "metered", "constrained")
    if len(flags) not in (4, 9) or set(flags) - {"+", "-"}:
        return "unknown"
    return " ".join(label for label, value in zip(labels, flags) if value == "+") or "none"


def system_resolver(home):
    states = session_flags(home / "root/private/var/idroid/session-resolver", rb"[+DT]{4}")
    for host, status in zip(("account.apple.com", "apps.apple.com", "gsa.apple.com", "testflight.apple.com"),
                            states.decode("ascii")):
        print(f"getaddrinfo  {host}  {STATUS[status]}")
    return states == b"++++"


def store_transport(home):
    """Report TLS availability separately from the App Store UI test."""
    states = session_flags(home / "root/private/var/idroid/session-content", rb"[+DST-]{4}")
    return content_transport(states, "Store content")


def content_transport(states, label):
    for name, code in zip(("public listing", "web catalog", "artwork", "trailers"), states.decode("ascii")):
        print(f"{label}  TLS  {name}  {STATUS[code]}")
    return states == b"++++"


def account_transport(result):
    """Emit only the four fixed TLS states from the normal app diagnostic."""
    if not re.fullmatch(rb"[+DST-]{4}", result):
        return False
    for host, code in zip(("account.apple.com", "appleid.cdn-apple.com", "idmsa.apple.com", "gsa.apple.com"),
                          result.decode("ascii")):
        print(f"Apple Account  TLS  {host}  {STATUS[code]}")
    return result == b"++++"


def wait_for(proc, seconds, condition, operation="iPhone boot"):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        if proc.poll() is not None:
            raise RuntimeError(f"{operation} stopped with status {proc.returncode}")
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
                                " cannot open the page ", " could not connect ", " could not load ",
                                " internet connection appears ", " network connection was lost ",
                                " an error occurred ", " cannot load page ", " failed to load ")):
        flags.append("connection-error")
    if " retry " in words or " try again " in words:
        flags.append("retry")
    if " unable to sign in " in words or " verification failed " in words:
        flags.append("sign-in-error")
    if " loading " in words:
        flags.append("loading")
    if " update required " in words or " software update " in words:
        flags.append("update-text")
    if any(s in words for s in (" personalised ads ", " personalized ads ", " personalized recommendations ",
                                " allow tracking ", " ask app not to track ", " allow notifications ")):
        flags.append("privacy-prompt")
    if " terms and conditions " in words or " terms of use " in words:
        flags.append("terms-text")
    if " continue " in words:
        flags.append("continue-text")
    if " welcome " in words:
        flags.append("welcome-text")
    elif " what s new " in words:
        flags.append("whats-new-text")
    if action in (b"P", b"U", b"H", b"O"):
        if " apple account " in words or " apple id " in words:
            flags.append("account")
        if any(s in words for s in (" sign in ", " sign into ", " email or phone ", " another apple device ")):
            flags.append("sign-in")
        if action == b"P" and any(s in words for s in (" don t have an apple account ", " don t have an account ",
                                                       " create apple account ", " create an apple account ",
                                                       " create a free apple account ", " create new apple account ")):
            flags.append("account-creation-link")
        if action == b"P" and (" name and birthday " in words or " name and date of birth " in words or
                               " first name " in words and " last name " in words):
            flags.append("account-name-form")
        if " create " in words and any(s in words for s in (" last name ", " first name ", " birthday ", " date of birth ")):
            flags.append("sign-up-form")
        if any(s in words for s in (" another apple device ", " sign in manually ", " sign in with email ",
                                    " use email or phone ")):
            flags.append("sign-in-choices")
        elif any(s in words for s in (" email or phone ", " email address or phone ", " email or mobile ",
                                      " enter your email ", " email address or mobile ")):
            flags.append("identifier-form")
        if action == b"P" and " settings " in words and sum(s in words for s in (
                " airplane mode ", " wi fi ", " bluetooth ", " cellular ", " battery ", " general ")) >= 2:
            flags.append("settings-list")
        if action != b"P" and " safari " in words:
            flags.append("safari-text")
        if action == b"O":
            # Exclude Safari's address bar when the page has not loaded.
            if re.search(r"\bi ?cloud\b(?! com\b)", words):
                flags.append("icloud-sign-in" if "sign-in" in flags else "icloud-text")
            if any(s in words for s in (" unsupported browser ", " browser is not supported ",
                                        " upgrade your browser ", " use a supported browser ")):
                flags.append("browser-error")
        if action == b"H" and "account" in flags and "sign-in" in flags:
            flags.append("account-web-sign-in")
    if action in (b"I", b"T", b"M", b"G"):
        if " app store " in words:
            flags.append("store-text")
        if " sign in " in words:
            flags.append("sign-in")
        if " account " in words and any(s in words for s in (
                " sign in ", " redeem ", " subscriptions ", " purchase history ", " media purchases ",
                " email or phone ", " forgot password ")):
            flags.append("store-account")
        if "store-text" in flags and {"welcome-text", "whats-new-text"}.intersection(flags):
            flags.append("store-intro")
        if sum(s in words for s in (" today ", " games ", " apps ", " arcade ", " search ")) >= 3:
            flags.append("store-tabs")
        if " testflight " in words or " test flight " in words:
            flags.append("testflight-title")
        if " garageband " in words or " garage band " in words:
            flags.append("garageband-title")
        if " get " in words:
            flags.append("get-button-text")
        if any(s in words for s in (" developer ", " age rating ", " reviews ", " ratings ", " preview ")):
            flags.append("product-details")
        if any(s in words for s in (" editors choice ", " app of the day ", " game of the day ",
                                    " new apps ", " top charts ", " try it free ", " in app purchases ")):
            flags.append("catalog-text")
    if action == b"C":
        for label in ("camera", "photo", "video", "portrait", "location", "allow", "access",
                      "microphone", "not available", "unable", "controls", "swipe", "styles",
                      "photographic", "choose", "set up later", "get started", "next", "skip",
                      "standard", "customize", "look", "done", "try", "tap", "edit", "zoom"):
            if " " + label + " " in words:
                flags.append(label.replace(" ", "-"))
    if action == b"F":
        for label in ("browse", "recents", "on my iphone", "icloud drive", "locations", "shared",
                      "audio files", "studio session", "no items", "not available", "content unavailable",
                      "couldn t communicate", "unable to load", "folder is empty"):
            if " " + label + " " in words:
                flags.append(label.replace(" ", "-"))
        if len(set(re.findall(r"\btrack ([1-9]|1[0-6])\b", words))) >= 2:
            flags.append("test-tracks")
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


def read_panel(action, frame, mode="11"):
    if not frame:
        return ("no-frame",), ()
    width, height, _, rgba = frame
    if width * height * 4 != len(rgba) or not 0 < len(rgba) <= panel.MAX_FRAME_BYTES:
        return ("invalid-frame",), ()
    # The green channel preserves contrast for black, white and system blue.
    # PGM over stdin avoids creating a screenshot or an OCR output file.
    result = (recognize(action, width, height, rgba[0::4], "11") if mode == "red" else
              recognize(action, width, height, rgba[1::4], mode))
    flags, boxes = result
    if action == b"I" and "store-tabs" in flags and "store-intro" in flags:
        # The feature list describes Search, Games and Apps. Do not
        # mistake those words in the body for controls below a sheet.
        where = store_tab_position(boxes, width, height)
        print("AppStore  tab position", where)
        if where == "feature-description":
            flags = tuple(f for f in flags if f != "store-tabs")
            result = flags, boxes
    if action == b"I" and intro_flags(flags, False):
        # A white-on-blue button often disappears in a full-page OCR pass.
        # Only try reading its label on the informational store screen.
        button = welcome_button(action, width, height, rgba)
        if not button and informational_copy(intro_words(boxes)) and not welcome_spans(width, height, rgba):
            button = footer_continue(width, height, rgba)
        if button:
            return flags + ("continue-text",), [*boxes, button]
    return result


def recognize(action, width, height, gray, mode):
    pixels = f"P5\n{width} {height}\n255\n".encode("ascii") + gray
    try:
        task = subprocess.run(["tesseract", "stdin", "stdout", "-l", "eng", "--psm", mode, "--dpi", "240", "tsv"],
                              input=pixels, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10,
                              env={"PATH": os.defpath, "OMP_THREAD_LIMIT": "1", "LC_ALL": "C"})
    except (OSError, subprocess.TimeoutExpired):
        return ("ocr-unavailable",), ()
    if task.returncode:
        return ("ocr-error",), ()
    boxes = []
    for line in task.stdout.decode("utf-8", errors="ignore").splitlines():
        fields = line.split("\t", 11)
        if len(fields) != 12 or fields[0] != "5":
            continue
        try:
            x, y, w, h = map(int, fields[6:10])
            confidence = float(fields[10])
        except ValueError:
            continue
        if 0 <= x < x + w <= width and 0 <= y < y + h <= height and 0 <= confidence <= 100:
            boxes.append((fields[11].lower(), x, y, w, h, confidence))
    return screen_flags(action, " ".join(box[0] for box in boxes)), boxes


def welcome_spans(width, height, rgba):
    """Find wide system-blue regions in the bottom of a phone frame."""
    if width < 320 or height < 600 or len(rgba) != width * height * 4:
        return []

    def blue(x, y):
        i = 4 * (width * y + x)
        r, g, b = rgba[i:i + 3]
        return b >= 173 and b - r > 100 and b - g > 36 and g <= 182

    spans, start = [], None
    # A translucent fill, a separator or a rounded end can interrupt a
    # single column. Require a solid band to either side of the label.
    left = [int(x * width) for x in (.22, .25, .28, .31)]
    right = [width - x - 1 for x in left]
    stop = int(.99 * height)
    for y in range(int(.58 * height), stop + 1):
        if y < stop and all(sum(blue(x, y) for x in side) >= 3 for side in (left, right)):
            if start is None:
                start = y
        elif start is not None:
            if .03 * height <= y - start <= .10 * height:
                spans.append((start, y))
            start = None
    return spans


def welcome_button(action, width, height, rgba):
    """Read the center of a single wide blue button. Never navigate by color alone."""
    spans = welcome_spans(width, height, rgba)
    if len(spans) != 1:
        return None
    top, bottom = spans[0]
    left, right = width // 4, 3 * width // 4
    # Avoid the rounded ends. Red provides extra contrast between white
    # lettering and light blue glass when green alone yields no word.
    for channel, threshold in ((1, 209), (0, 165)):
        gray = b"".join(rgba[4 * (width * y + left) + channel:4 * (width * y + right):4]
                        for y in range(top, bottom))
        gray = gray.translate(bytes(255 if x < threshold else 0 for x in range(256)))
        flags, words = recognize(action, right - left, bottom - top, gray, "7")
        if not words and not flags:
            continue
        if flags != ("continue-text",) or len(words) != 1:
            return None
        label, x, y, w, h, confidence = words[0]
        if (label != "continue" or confidence < 85 or not .15 < w / width < .37
                or abs((y + h / 2) / (bottom - top) - .5) > .17):
            return None
        return label, left + x, top + y, w, h, confidence
    return None


def panel_flags(action, frame):
    return read_panel(action, frame)[0]


def footer_continue(width, height, rgba):
    """A plain or glass footer must agree across two independent OCR passes."""
    if width < 320 or height < 600 or len(rgba) != width * height * 4:
        return None
    top, bottom = int(height * .61), int(height * .97)
    first = None
    for channel, mode, margin in ((0, "11", .12), (1, "6", .21)):
        side = int(margin * width)
        gray = b"".join(rgba[4 * (width * y + side) + channel:4 * (width * (y + 1) - side):4]
                        for y in range(top, bottom))
        flags, boxes = recognize(b"I", width - 2 * side, bottom - top, gray, mode)
        if flags != ("continue-text",) or interactive_copy(intro_words(boxes)):
            return None
        labels = [b for b in boxes if b[0] == "continue"]
        if len(labels) != 1:
            return None
        label, x, y, w, h, confidence = labels[0]
        x, y = x + side, y + top
        if (confidence < 90 or not .15 < w / width < .37 or not .01 < h / height < .05
                or abs((x + w / 2) / width - .5) > .04 or not .68 < (y + h / 2) / height < .955):
            return None
        # A word in the middle of a paragraph is not a button.
        if any(b[0] != label and abs(b[2] + top + b[4] / 2 - y - h / 2) < h for b in boxes):
            return None
        if first and (abs(first[1] - x) > .01 * width or abs(first[2] - y) > .005 * height):
            return None
        first = label, x, y, w, h, confidence
    return first


def store_regions(frame):
    """Read the header, body and footer separately. Diagnostic only, never used for input."""
    if not frame:
        return
    width, height, _, rgba = frame
    if width < 320 or height < 600 or len(rgba) != width * height * 4 or len(rgba) > panel.MAX_FRAME_BYTES:
        return
    # A centred sheet can include a dimmed store page underneath it.
    # Tesseract can combine the two layers into a misleading heading.
    # Check a narrower region of the page and the red channel for white
    # on glass text. Report known features only, never the recognized text.
    for label, low, high in (("header", .06, .41), ("body", .35, .72), ("footer", .66, .97)):
        top, bottom = int(height * low), int(height * high)
        side = width // 12
        crop = b"".join(rgba[4 * (width * y + side):4 * (width * (y + 1) - side):4]
                        for y in range(top, bottom))
        flags, boxes = recognize(b"I", width - 2 * side, bottom - top, crop, "6")
        words = intro_words(boxes)
        extra = [key for key in ("continue", "done", "next", "privacy", "advertising", "notifications",
                                  "games", "updates", "today", "search", "apps", "redeem", "subscriptions",
                                  "payment", "connect", "account", "dismiss", "loading", "terms", "purchase",
                                  "version history", "purchases", "turn on", "get started", "learn more")
                 if " " + key + " " in words]
        if any(t in words for t in INTRO_TITLES):
            extra.append("intro-heading")
        coverage = "empty" if not boxes else "short" if len(boxes) < 7 else "text"
        yield label, coverage, *flags, *(s.replace(" ", "-") for s in extra)


def feature_footer(frame):
    """Diagnose clipped text or narrow controls. Never return screen content or action targets."""
    if not frame:
        return
    width, height, _, rgba = frame
    if width < 320 or height < 600 or len(rgba) != width * height * 4 or len(rgba) > panel.MAX_FRAME_BYTES:
        return
    # A pill may be narrower than the wide button recognized above.
    # Only report broad coverage bands. Neither color nor a partial
    # label on this crop permits the observer to press a control.
    for name, start, stop in (("lower", .68, .87), ("bottom", .87, .988)):
        top, bottom = round(height * start), round(height * stop)
        side = width // 10
        red = bytearray()
        fill = blue = 0
        for y in range(top, bottom):
            line = rgba[(width * y + side) * 4:(width * (y + 1) - side) * 4]
            red.extend(line[::4])
            if y % 5:
                continue
            colors = sum(b > 168 and b - r > 86 and b - g > 28
                         for r, g, b in zip(line[::32], line[1::32], line[2::32]))
            fill += colors * 32 > len(line) * .28
            blue += colors * 32 > len(line) * .04
        level = ("solid-blue" if fill * 5 > .018 * height else
                 "blue-details" if blue * 5 > .006 * height else "no-blue")
        # Resolve white lettering independently of its surroundings.
        gray = bytes(red).translate(bytes(255 if x < 174 else 0 for x in range(256)))
        _, boxes = recognize(b"I", width - 2 * side, bottom - top, gray, "11")
        words = intro_words(boxes)
        labels = [s.replace(" ", "-") for s in ("continue", "next", "done", "not now", "learn more",
                  "privacy", "data", "personalized", "notifications", "purchases", "settings", "app store",
                  "allow", "turn on", "share", "terms", "accept", "decline", "ads", "get started")
                  if " " + s + " " in words]
        content = "empty" if not boxes else "brief" if len(boxes) < 6 else "paragraph"
        yield name, level, content, *labels


def question_text(token):
    return token.replace("’", "'").removesuffix("›").removesuffix("?")


def registration_link(boxes, width, height, frame=None):
    """A navigation link on the two-method sheet, never an account form."""
    labels = [(question_text(b[0]), *b[1:]) for b in boxes]
    lines = []
    for label in ("don't have an apple account", "don't have an account", "create a free apple account",
                  "create apple account", "create an apple account", "create new apple account"):
        words = tuple(label.split())
        for i in range(len(labels) - len(words) + 1):
            row = labels[i:i + len(words)]
            if tuple(b[0] for b in row) == words:
                lines.append((words, row))
    if len(lines) != 1:
        return None
    words, row = lines[0]
    # The apostrophe in the first word can lower full-page OCR confidence.
    # Never relax the final confidence requirement or act on the crop alone.
    target = next(row_positions(row, width, height, words, .46, .95, minimum=40), None)
    if target and .3 < target[0] < .7 and min(b[5] for b in row) >= 80:
        return target
    if not frame or frame[:2] != (width, height) or words[0] != "don't":
        return None
    if not target:
        # Sparse OCR sometimes overlaps two adjacent blue words by
        # a few pixels. Use this approximate location only to validate a
        # separate full-width line reading. Never tap this estimate.
        if (min(b[5] for b in row) < 40 or row[0][5] < 80 or
                any(not (-.01 * width <= b[1] - a[1] - a[3] <= .07 * width and
                         abs(b[2] - a[2]) <= .012 * height) for a, b in zip(row, row[1:]))):
            return None
        target = ((row[0][1] + row[-1][1] + row[-1][3]) / (2 * width),
                  (row[0][2] + row[0][4] / 2) / height)
    if not .3 < target[0] < .7 or not .46 < target[1] < .95:
        return None
    rgba = frame[3]
    if len(rgba) != 4 * width * height or len(rgba) > panel.MAX_FRAME_BYTES:
        return None
    margin = max(3, int(height * .004))
    top = max(0, min(b[2] for b in row) - margin)
    bottom = min(height, max(b[2] + b[4] for b in row) + margin)
    if not .01 < (bottom - top) / height < .06:
        return None
    gray = b"".join(rgba[4 * width * y:4 * width * (y + 1):4] for y in range(top, bottom))
    _, line = recognize(b"P", width, bottom - top, gray, "7")
    check = [(question_text(b[0]), b[1], b[2] + top, *b[3:]) for b in line]
    if tuple(b[0] for b in check) != words:
        return None
    second = next(row_positions(check, width, height, words, .46, .95, minimum=85), None)
    if second and all(abs(a - b) < .01 for a, b in zip(second, target)):
        return second
    return None


def registration_barrier(boxes):
    """Diagnose skipped navigation without returning any text from a frame."""
    words = " " + " ".join(b[0].strip(".,:?!") for b in boxes) + " "
    for name, phrases in (
            ("name-or-birth", ("first name", "last name", "birthday", "birth")),
            ("confirm-action", ("confirm", "done", "ok", "submit", "send")),
            ("agreement", ("allow", "accept", "terms", "agree")),
            ("next-step", ("continue", "next")),
            ("other-account", ("already have",)),
            ("billing", ("payment",)),
            ("verification-step", ("verify", "code", "verification")),
            ("error-alert", ("error",))):
        if any(" " + phrase + " " in words for phrase in phrases):
            return name
    return None


def registration_controls(boxes, width, height):
    """Separate the QR sign-in option from verification or code entry."""
    labels = [question_text(b[0]).strip(".,:") for b in boxes]
    # The description between Use Another Apple Device and Sign In
    # Manually can say "sign in and verify" or "verify your identity".
    # This is explanatory text above both the manual option and
    # the registration question. Sparse OCR can reorder text blocks.
    if (labels.count("verify") == 1 and labels.count("manually") == 1 and
            labels.count("don't") == 1 and "another" in labels and
            not set(labels).intersection(("code", "verification", "confirm", "resend", "digit",
                                          "passcode", "sent", "one-time", "type", "submit"))):
        j, k, m = (labels.index(word) for word in ("verify", "manually", "don't"))
        # "Another" also occurs in the prose. Identify the option by
        # its full label rather than the first occurrence of that word.
        devices = [n for n in range(len(labels)-2) if labels[n:n+3] == ["another", "apple", "device"]]
        if not devices:
            return boxes
        i = min(devices, key=lambda n: boxes[n][2])
        a, b, c, d = (boxes[n][2] / height for n in (i, j, k, m))
        # The iPhone 14 at 390 × 844 also puts the question above
        # both sign-in options. Here "verify your identity" is in the
        # manual method's password description. Match the two complete
        # descriptions and their positions, never a separate Verify row.
        if (.46 < d < a - .015 and a + .045 < c < b - .014 and b < .96 and
                labels.count("another") == 2 and labels.count("enter") == 1 and
                labels.count("bring") == 1 and labels.count("nearby") == 1 and
                labels[m:m+3] == ["don't", "have", "an"] and labels[k-2:k] == ["sign", "in"] and
                labels[j:j+3] == ["verify", "your", "identity"] and
                min(boxes[n][5] for n in (i, j, k)) >= 80):
            bring, nearby, enter = (boxes[labels.index(word)][2] / height for word in ("bring", "nearby", "enter"))
            device = intro_words([box for box in boxes if a + .008 < box[2] / height < c - .008])
            manual = intro_words([box for box in boxes if c + .008 < box[2] / height < b + .04])
            if (a + .008 < bring <= nearby + .008 and nearby < c - .008 and
                    c + .008 < enter <= b + .008 and b - enter < .16 and
                    all(phrase in device for phrase in (" bring ", " another ", " nearby ", " to sign in ")) and
                    all(phrase in manual for phrase in (" enter ", " password ", " verify your identity ")) and
                    not any(s in labels for s in ("approve", "keyboard", "forgot", "touch", "cancel", "reset"))):
                return boxes[:j] + boxes[j + 1:]
        description = [item for item in boxes if a + .01 < item[2] / height < c - .01]
        words = intro_words(description)
        if (.12 < a < b < c < d < .95 and b - a > .013 and c - b > .015 and d - c > .05 and
                labels[i:i+3] == ["another", "apple", "device"] and
                (" sign in and verify " in words and
                 any(term in words for term in (" nearby ", " iphone ", " ipad ")) or
                 " nearby " in words and " verify your identity " in words) and
                labels[k-2:k] == ["sign", "in"] and labels[m:m+3] == ["don't", "have", "an"] and
                all(boxes[v][2] / height > c for v, token in enumerate(labels) if token == "enter") and
                min(boxes[n][5] for n in (i, j, k)) >= 80):
            return boxes[:j] + boxes[j + 1:]
        # Some layouts lead with the manual option, or describe how to
        # verify identity before the other-device heading. An isolated
        # Verify action is never explanatory. Require the full sentence
        # and both navigation options, above an independent question.
        copy = intro_words([box for box in boxes if .10 < box[2] / height < d - .04])
        if (1 < labels.count("another") <= 3 and
                all(.10 < p < d - .04 for p in (a, b, c)) and d < .95 and abs(c - a) > .04 and
                labels[j:j+3] == ["verify", "your", "identity"] and
                labels[k-2:k] == ["sign", "in"] and labels[m:m+3] == ["don't", "have", "an"] and
                all(phrase in copy for phrase in (" bring ", " nearby ", " to sign in ", " verify your identity ",
                                                   " another apple device ", " sign in manually ", " password ")) and
                all(c < boxes[n][2] / height < d - .04 for n, word in enumerate(labels) if word == "enter") and
                min(boxes[n][5] for n in (i, j, k)) >= 80):
            return boxes[:j] + boxes[j + 1:]
    if labels.count("code") != 1 or labels.count("qr") != 1:
        return boxes
    i = labels.index("code")
    if i == 0 or labels[i - 1] != "qr" or any(s in labels for s in (
            "enter", "verification", "verify", "resend", "digit", "sent", "type", "confirm")):
        return boxes
    # Only the description above a separate, independently matched
    # account creation link. The QR row itself is never selected.
    a, b = boxes[i-1:i+1]
    if (min(a[5], b[5]) < 85 or not .15 < a[2] / height < .78
            or abs(a[2] - b[2]) > .01 * height or not 0 <= b[1] - a[1] - a[3] <= .035 * width
            or not any(s in ("don't", "create") and item[2] > b[2] + .05 * height
                       for s, item in zip(labels, boxes))):
        return boxes
    return boxes[:i] + boxes[i + 1:]


def settings_row(flags, boxes, width, height, registration=False, frame=None):
    """Only navigation rows of a fresh signed-out Preferences screen."""
    # On first boot Settings sometimes shows only "Apple Account" while
    # loading its subtitle. Require the full Settings landmarks in that case.
    if "account" not in flags or ("sign-in" not in flags and "settings-list" not in flags) or set(flags) - {
            "account", "sign-in", "settings-list", "sign-in-choices", "account-creation-link"}:
        return None
    controls = registration_controls(boxes, width, height) if registration and "sign-in-choices" in flags else boxes
    if any(b[0].strip(".,:?!") in ("ok", "agree", "allow", "verify", "error", "code", "submit") for b in controls):
        return None
    words = " " + " ".join(b[0].strip(".,:?!") for b in boxes) + " "
    # Some versions show the registration link beside both sign-in
    # options. Only navigate an explicit manual row on this variant.
    if "account-creation-link" in flags and ("sign-in-choices" not in flags
            or " sign in manually " not in words or " another apple device " not in words):
        return None
    if registration and "sign-in-choices" in flags:
        if set(flags) != {"account", "sign-in", "account-creation-link", "sign-in-choices"}:
            return None
        if registration_barrier(controls):
            return None
        return registration_link(boxes, width, height, frame)
    # A manual sign-in row may have explanatory text about entering
    # a password underneath. Never act on a password field or keyboard.
    if " password " in words and ("sign-in-choices" not in flags or " another apple device " not in words
                                 or " sign in manually " not in words):
        return None
    if "settings-list" in flags and "sign-in-choices" not in flags:
        labels = [("apple", "account")]
        top, bottom = 0.1, 0.43
    elif "sign-in-choices" in flags and "settings-list" not in flags:
        # Prefer the explicit manual row if the description underneath
        # mentions the identifier as well. Do not tap the description.
        labels = ([("sign", "in", "manually")] if " sign in manually " in words
                  else [("email", "or", "phone", "number")])
        top, bottom = 0.25, 0.93
    else:
        return None
    hits = []
    for label in labels:
        hits.extend(row_positions(boxes, width, height, label, top, bottom))
    return hits[0] if len(hits) == 1 else None


def row_positions(boxes, width, height, label, top, bottom, minimum=80):
    for i in range(len(boxes) - len(label) + 1):
        row = boxes[i:i + len(label)]
        if tuple(b[0] for b in row) != label or min(b[5] for b in row) < minimum:
            continue
        if any(not (0 <= b[1] - (a[1] + a[3]) <= width * .05 and
                    abs(b[2] - a[2]) <= height * .012) for a, b in zip(row, row[1:])):
            continue
        x = (row[0][1] + row[-1][1] + row[-1][3]) / (2 * width)
        y = (row[0][2] + row[0][4] / 2) / height
        if .1 < x < .9 and top < y < bottom:
            yield x, y


def intro_flags(flags, button):
    expected = {"store-text", "store-intro"}
    if button:
        expected.add("continue-text")
    return set(flags) in (expected | {"welcome-text"}, expected | {"whats-new-text"})


INTRO_TITLES = (" welcome to the app store ", " what s new in the app store ", " what s new in app store ",
                " what s new on the app store ", " what s new on app store ")


def intro_words(boxes):
    return " " + " ".join(re.findall(r"[a-z0-9]+", " ".join(b[0] for b in boxes))) + " "


def store_tab_position(boxes, width, height):
    if iphone_store.tab_geometry(boxes, width, height):
        return "aligned-bottom-row"
    labels = [b for b in boxes if b[0].strip(".,:!?") in iphone_store.TABS]
    if any((b[2] + b[4] / 2) / height >= .83 for b in labels):
        return "lower-labels"
    body = {b[0].strip(".,:!?") for b in labels if b[5] >= 75 and .1 < (b[2] + b[4] / 2) / height < .83}
    words = intro_words(boxes)
    if (len(body) >= 3 and " purchases " in words and " notifications " in words and
            any(t in words for t in INTRO_TITLES)):
        return "feature-description"
    return "unconfirmed"


def store_error_layout(frame, boxes):
    """A fixed description for a blocked first-run check. No text or input coordinates leave here."""
    width, height, _, rgba = frame
    if (width < 320 or height < 600 or len(rgba) != width * height * 4 or len(rgba) > panel.MAX_FRAME_BYTES or
            any(len(b) != 6 for b in boxes)):
        return ("invalid-frame",)
    tokens = [b[0].strip(".,:!?") for b in boxes]
    pairs = [i for i in range(len(tokens) - 1) if tokens[i:i + 2] == ["could", "not"]]
    if len(pairs) != 1:
        return ("ambiguous-phrase",)
    left, right = boxes[pairs[0]:pairs[0] + 2]
    confidence = "high-confidence" if min(left[5], right[5]) >= 80 else "low-confidence"
    if min(left[2] + left[4], right[2] + right[4]) - max(left[2], right[2]) < min(left[4], right[4]) * .5:
        return (confidence, "separate-rows")
    gap = right[1] - left[1] - left[3]
    if not -2 <= gap <= min(width * .05, max(left[4], right[4]) * 1.6):
        return (confidence, "separate-columns")
    y = (left[2] + left[4] / 2) / height
    region = "heading" if y < .32 else "body" if y < .75 else "footer"
    size = "large" if (left[4] + right[4]) / 2 > height * .023 else "small"
    margin = round(.005 * height)
    top = max(0, min(left[2], right[2]) - margin)
    bottom = min(height, max(left[2] + left[4], right[2] + right[4]) + margin)
    # Read the line separately in red. Never substitute this crop for a
    # full screen or change whether the navigation check permits a tap.
    _, line = recognize(b"I", width, bottom - top, rgba[4 * width * top:4 * width * bottom:4], "7")
    words = intro_words(line)
    context = [t.replace(" ", "-") for t in (
        "could not", "could not be", "connect", "load", "save", "find", "set up", "complete", "download",
        "install", "update", "sign in", "verify", "app store", "request", "purchases", "notifications",
        "personalized", "account", "server", "network", "retry", "ok") if " " + t + " " in words]
    # A cropped line may end in "could not". Classify nearby words in
    # the original layout too, including wrapped verbs. Keep those hints
    # separate from the independent confirmation of the original phrase.
    baseline = max(left[2] + left[4], right[2] + right[4])
    radius = min(height * .065, max(left[4], right[4]) * 3.5)
    nearby = intro_words([b for b in boxes if b[5] >= 75 and abs(b[2] + b[4] - baseline) <= radius])
    for term in ("connect", "load", "save", "open", "find", "set up", "complete", "download",
                 "install", "update", "sign in", "verify", "display", "access", "get", "process",
                 "create", "apply", "send", "determine", "retrieve", "contact", "fetch", "start",
                 "purchase", "purchases", "notifications", "personalized", "account", "server",
                 "network", "request", "connection", "permission", "information", "content",
                 "preferences", "settings", "data", "internet", "error", "later", "again"):
        if " " + term + " " in nearby:
            context.append("near-" + term.replace(" ", "-"))
    return (confidence, "same-line", region, size, *context)


def welcome_markers(frame, boxes):
    """Output only an allowlist of fixed categories, even on an unexpected dialog."""
    width, height, _, rgba = frame
    words = intro_words(boxes)
    spans = welcome_spans(width, height, rgba)
    yield "intro-heading" if any(t in words for t in INTRO_TITLES) else "other-heading"
    yield ("no-blue-button", "one-blue-button", "several-blue-buttons")[min(2, len(spans))]
    for label in ("get started", "next", "done", "learn more", "privacy", "terms", "by continuing",
                  "account", "purchases", "features", "notifications", "advertising", "personalized",
                  "could not", "could not be completed", "could not be saved", "could not connect",
                  "could not load", "cannot connect", "unable to", "try again", "request", "ok",
                  "what s new on", "what s new in", "what s new with", "what s new for"):
        if " " + label + " " in words:
            yield label.replace(" ", "-") + "-text"
    # On a fresh guest even an informational page may scroll at narrow
    # widths. Report known landmarks only, without coordinates or contents.
    for name, label in (("heading", "new"), ("store", "store"), ("label", "continue")):
        for box in boxes:
            if len(box) == 6 and box[0].strip(".,:?!") == label:
                y = (box[2] + box[4] / 2) / height
                band = "top" if y < .32 else "body" if y < .65 else "lower"
                yield name + "-" + band
                break
    if boxes and all(len(box) == 6 for box in boxes) and not any(b[2] / height > .67 for b in boxes):
        yield "no-lower-text"
    if any(t in words for t in INTRO_TITLES) and not spans:
        for group, parts in (
                ("permission", ("terms", "agree", "accept", "consent", "by continuing", "allow", "tracking",
                                "personalized ads", "personalised ads", "share my", "enable", "opt in", "opt out")),
                ("checkout", ("payment", "pay", "install", "buy", "subscribe", "authorize")),
                ("action", ("turn on", "cancel", "decline", "sign in", "get"))):
            if any(" " + part + " " in words for part in parts):
                yield group + "-copy"


def interactive_copy(words):
    return any((" " + phrase + " ") in words for phrase in (
        "terms", "agree", "accept", "by continuing", "consent", "privacy", "subscribe", "authorize", "sign in",
        "allow", "tracking", "cancel", "decline", "turn on", "payment", "pay", "install", "buy", "get",
        "personalized ads", "personalised ads", "share my", "enable", "opt in", "opt out",
        "error", "failed", "try again", "password", "confirm", "authentication"))


def informational_copy(words):
    return any(t in words for t in INTRO_TITLES) and not interactive_copy(words)


def store_intro_target(flags, boxes, width, height):
    # Match only the informational first launch. Never continue through a
    # prompt for consent, privacy choices, terms, login or installation.
    if not intro_flags(flags, True):
        return None, "no-button" if intro_flags(flags, False) else "other-screen"
    words = intro_words(boxes)
    if not any(t in words for t in INTRO_TITLES) or words.split().count("continue") != 1:
        return None, "title-or-label"
    if interactive_copy(words):
        return None, "interactive-text"
    if iphone_store.barrier((), boxes) == "error":
        return None, "error"
    hits = list(row_positions(boxes, width, height, ("continue",), .62, .955))
    if len(hits) != 1 or not .40 < hits[0][0] < .60:
        return None, "button-position-or-confidence"
    return hits[0], "informational"


def store_intro_row(flags, boxes, width, height):
    return store_intro_target(flags, boxes, width, height)[0]


def store_intro_scroll(flags, boxes, frame):
    """A long informational sheet can push the footer below the viewport."""
    if not frame or not intro_flags(flags, False) or "whats-new-text" not in flags:
        return False
    words = intro_words(boxes)
    # "Get notified" in a description is not a Get button. This limited
    # exception applies only to a scroll, never to the Continue action.
    description = re.sub(r" get (?:notified|notifications|updates|reminders) ", " ", words)
    if not informational_copy(description) or any(" " + t + " " in words for t in (
            "done", "next", "continue", "skip", "dismiss", "review", "privacy", "change settings")):
        return False
    width, height, _, rgba = frame
    if width < 320 or height < 600 or len(rgba) != width * height * 4 or welcome_spans(width, height, rgba):
        return False
    # Require the familiar, noninteractive feature list and visible copy
    # low on the page. Never scroll a loaded store listing or a dialog.
    return (" purchases " in words and " notifications " in words and
            any(b[2] > .67 * height and b[5] >= 80 for b in boxes))


def scroll_sheet(sock):
    # Cover enough of the list to expose an off-screen footer on the
    # 360-point layout. Stay away from the bottom tab and gesture bars.
    panel.touch(sock, 0, .82, .70)
    for step in range(1, 13):
        time.sleep(.02)
        panel.touch(sock, 1, .82, .70 - step * .04)
    panel.touch(sock, 2, .82, .22)


def sheet_title_check(flags, boxes, frame, scrolled=False):
    """Identify the heading of a read-only What's New sheet."""
    if not frame:
        return None, "other-screen"
    expected = {"store-text", "whats-new-text", "store-intro"}
    if set(flags) == expected:
        # Some layouts list the tab names in the body, with no visible
        # navigation bar. Require the whole feature list to have survived
        # a scroll before trying to dismiss the sheet by its title.
        if not scrolled or store_tab_position(boxes, *frame[:2]) != "feature-description":
            return None, "other-screen"
    elif set(flags) != expected | {"store-tabs"}:
        return None, "other-screen"
    # The loaded tabs behind a sheet disqualify every button. Only allow
    # dragging the title of the familiar informational feature list.
    if not store_intro_scroll(tuple(f for f in flags if f != "store-tabs"), boxes, frame):
        return None, "feature-list-unconfirmed"
    words = intro_words(boxes)
    if any(" " + s + " " in words for s in ("account", "subscribe", "free trial", "purchase history",
                                              "redeem", "pre order", "price", "offer", "settings")):
        return None, "other-controls"
    width, height = frame[:2]
    hits = []
    for i, (token, x, y, w, h, confidence) in enumerate(boxes):
        if token == "new" and confidence >= 85 and .12 * width < x + w / 2 < .88 * width:
            center = (y + h / 2) / height
            if .062 < center < .32 and .011 < h / height < .064:
                hits.append((((x + w / 2) / width, center), i))
    if len(hits) == 1:
        return hits[0][0], "identified"
    # The feature list may also begin with "New". Only resolve the
    # ambiguity for an exact heading, separate from all the other lines.
    if len(hits) > 1:
        (point, index), *others = sorted(hits, key=lambda hit: hit[0][1])
        if (index > 0 and question_text(boxes[index - 1][0]) == "what's" and
                boxes[index - 1][5] >= 85 and index + 1 < len(boxes) and
                boxes[index + 1][0] in ("on", "in") and boxes[index + 1][5] >= 85 and
                all(hit[1] - point[1] > .065 for hit, _ in others)):
            return point, "heading-above-description"
    return None, "title-position-or-confidence" if not hits else "multiple-titles"


def store_sheet_heading(flags, boxes, frame):
    return sheet_title_check(flags, boxes, frame)[0]


def pull_sheet(sock, start):
    """Drag down from the title. Never select a button or make a choice."""
    x, y = start
    panel.touch(sock, 0, x, y)
    for step in range(1, 19):
        time.sleep(.015)
        panel.touch(sock, 1, x, y + (.84 - y) * step / 18)
    panel.touch(sock, 2, x, .84)


def after_store_drag(kernel, sock, frames, target):
    """A full-screen welcome may refuse dismissal. Try a single nonselecting scroll."""
    if frames.closed or not foreground(kernel, target):
        return
    frame = frames.last
    flags, boxes = read_panel(b"I", frame)
    print("AppStore  after drag", *(flags or ("none-recognized",)))
    if frames.last != frame:
        return
    title = store_sheet_heading(flags, boxes, frame)
    if not title:
        return
    second = store_sheet_heading(*read_panel(b"I", frame, "6"), frame)
    if (not second or any(abs(a - b) >= .01 for a, b in zip(title, second)) or
            frames.closed or frame != frames.last or not foreground(kernel, target)):
        return
    print("AppStore  scroll confirmed feature list after unchanged drag")
    scroll_sheet(sock)
    time.sleep(3)
    if not frames.closed and foreground(kernel, target):
        after, boxes = read_panel(b"I", frames.last)
        print("AppStore  after feature scroll", *(after or ("none-recognized",)))
        for markers in store_regions(frames.last):
            print("AppStore  scrolled section", *markers)


def registration_page(flags, boxes):
    """Classify the page following the signed-out question. Never return its text."""
    words = intro_words(boxes)
    def any_copy(*choices):
        return any(f" {s} " in words for s in choices)
    if any_copy("too many", "maximum number", "cannot create", "could not create", "cannot be created",
                "can t be created", "not available", "try again later", "unable to create"):
        return "creation-unavailable"
    for error in ("connection-error", "sign-in-error", "update-text", "terms-text", "loading"):
        if error in flags:
            return error
    if "sign-in-choices" in flags:
        return "sign-in-choices"
    if any_copy("verification code", "verify your identity", "verify your email", "enter passcode"):
        return "verification"
    if "account-name-form" in flags:
        return "account-name-form"
    if any_copy("birthday", "birth date", "date of birth", "when were you born"):
        return "birthday"
    if any_copy("age range", "age group", "how old", "child or teen"):
        return "age-range"
    if any_copy("first name", "last name", "given name", "family name"):
        return "name-field"
    if any_copy("country or region", "country region"):
        return "region"
    if any_copy("data privacy", "personal information", "about your privacy"):
        return "privacy"
    if "identifier-form" in flags:
        return "identifier-form"
    if "account-creation-link" in flags:
        return "creation-option"
    return "unconfirmed"


def observe_account_page(kernel, frames, before, *, registration):
    """No input after the signed-out choice. Never select an age or enter account data."""
    label = "Settings registration" if registration else "Settings manual sign-in"
    for attempt in range(10):
        if attempt:
            time.sleep(3)
        if frames.closed or not foreground(kernel, b"P") or "Preferences" not in processes(kernel):
            print(label, "result  no longer in front")
            return
        frame = frames.last
        if not frame or frame == before:
            continue
        first = registration_page(*read_panel(b"P", frame, "11"))
        second = registration_page(*read_panel(b"P", frame, "red" if attempt % 2 else "6"))
        print(label, "observation ", first, second)
        if (first == second and first not in ("unconfirmed", "loading", "sign-in-choices")
                and frames.last == frame and not frames.closed and foreground(kernel, b"P")):
            print(label, "result ", first)
            return
    print(label, "result  unconfirmed")


def store_launch_copy(flags, boxes, width, height):
    """Tab names can appear in a partial launch frame before the first-run sheet."""
    return (bool(flags) and set(flags) <= {"store-text", "store-tabs"} and
            not iphone_store.tab_geometry(boxes, width, height))


def observe_screen(proc, kernel, sock, frames, name, action, target, registration=False):
    # StoreKit and WebKit can launch a foreground process long before
    # rendering their first page, particularly on the CI CPU renderer.
    expected = {b"P": {"identifier-form", "sign-in-choices", "settings-list", "account-name-form", "sign-up-form"},
                b"I": {"store-tabs", "store-intro", "catalog-text"},
                b"M": {"store-account", "sign-in", "store-intro"},
                b"T": {"testflight-title"},
                b"G": {"garageband-title"},
                b"H": {"account-web-sign-in"},
                b"O": {"icloud-sign-in"},
                b"U": {"sign-up-form"}}[action]
    tapped = set()
    scroll_candidate = None
    heading_candidate = None
    registration_candidate = None
    button_candidate = None
    checked_error = False
    # The store can need two passes each for a scroll and for a button
    # that it revealed. Reserve a final read for the page after navigation.
    # The first Vulkan frame can be the launch screen for over 30 s.
    # Leave room for a second independent read and the page after the tap.
    slow_store = action in (b"I", b"M", b"T", b"G") and os.getenv("IDROID_STORE_COMPOSITOR") == "1"
    last = 18 if slow_store else 5 if action in (b"I", b"P") else 3
    for attempt in range(last + 1):
        if not foreground(kernel, target) or name not in processes(kernel) or frames.closed:
            return
        frame = frames.last
        # A busy background can change through both sparse reads. Give the
        # successful segmentation mode another chance on the settled sheet.
        mode = "6" if attempt % 2 else "11"
        if registration and attempt >= 3 and attempt % 2:
            # A whole-page block pass sometimes joins the multi-line
            # description with the blue question. Confirm on red instead.
            mode = "red"
        if action == b"P" and not registration and attempt == 2:
            time.sleep(1)
            frame = frames.last
        flags, boxes = read_panel(action, frame, mode)
        print(f"{name}  visible markers", *(flags or ("none-recognized",)))
        if attempt == 0 and action in (b"I", b"M", b"T", b"G") and "store-intro" in flags:
            for markers in store_regions(frame):
                print("AppStore  section", *markers)
        if action in (b"P", b"I") and frame:
            if action == b"P":
                row = settings_row(flags, boxes, *frame[:2], registration, frame)
            else:
                row, reason = store_intro_target(flags, boxes, *frame[:2])
                print("AppStore  navigation check", reason)
                if "store-intro" in flags:
                    print("AppStore  welcome markers", *welcome_markers(frame, boxes))
                    if not checked_error and reason == "error" and " could not " in intro_words(boxes):
                        print("AppStore  error layout", *store_error_layout(frame, boxes))
                        checked_error = True
                if row:
                    confirmed = (button_candidate and button_candidate[0] == frame and
                                 button_candidate[1] != mode and
                                 iphone_store.matching_point(button_candidate[2], row))
                    print("AppStore  Continue confirmation", "confirmed" if confirmed else
                          "candidate" if not button_candidate else
                          "page changed" if button_candidate[0] != frame else "position unconfirmed")
                    button_candidate = (frame, mode, row)
                    if not confirmed:
                        continue
                else:
                    button_candidate = None
            page = "store-welcome" if action == b"I" else (
                "settings-list" if "settings-list" in flags else "sign-in-choices")
            if "whats-new-text" in flags and action == b"I":
                page = "store-whats-new"
            if action == b"I" and not tapped and attempt < last and store_intro_scroll(flags, boxes, frame):
                # Two OCR modes must agree on an unchanged frame. A scroll
                # never gives permission to tap the newly exposed area.
                if frame == scroll_candidate and frame == frames.last and foreground(kernel, target):
                    print("AppStore  scroll informational feature list")
                    tapped.add("scroll")
                    scroll_sheet(sock)
                    time.sleep(2)
                    continue
                print("AppStore  scroll candidate", "stable" if frame == frames.last else "changing")
                scroll_candidate = frame
            else:
                scroll_candidate = None
            if (action == b"I" and tapped <= {"scroll"} and "store-intro" in flags
                    and ("store-tabs" in flags or "scroll" in tapped and intro_flags(flags, False))):
                heading, status = sheet_title_check(flags, boxes, frame, "scroll" in tapped)
                print("AppStore  informational sheet title", status)
                if status == "other-controls":
                    copy = intro_words(boxes)
                    print("AppStore  sheet context", *(marker for marker, keys in (
                        ("account-copy", ("account", "redeem", "purchase history")),
                        ("offer-copy", ("subscribe", "free trial", "pre order", "price", "offer")),
                        ("settings-copy", ("settings",))) if any(" " + key + " " in copy for key in keys)))
                if heading and frames.last == frame:
                    confirmed = heading_candidate and heading_candidate[0] == frame and heading_candidate[2] != mode and all(
                        abs(a - b) < .01 for a, b in zip(heading_candidate[1], heading))
                    if confirmed and foreground(kernel, target):
                        print("AppStore  drag down from informational title")
                        pull_sheet(sock, heading)
                        time.sleep(4)
                        if "scroll" not in tapped:
                            after_store_drag(kernel, sock, frames, target)
                        elif not frames.closed and foreground(kernel, target):
                            after = panel_flags(b"I", frames.last)
                            print("AppStore  after title drag", *(after or ("none-recognized",)))
                        return
                    heading_candidate = (frame, heading, mode)
                    time.sleep(1)
                    continue
                heading_candidate = None
                if attempt < last and (heading or status in ("title-position-or-confidence",
                        "feature-list-unconfirmed", "multiple-titles", "other-controls")):
                    if heading:
                        # The sequence can change during the extra crops on
                        # the first read. Keep both confirmations mandatory.
                        print("AppStore  sheet changed while reading, waiting for a settled frame")
                    time.sleep(1)
                    continue
            if attempt == 0 and action == b"P" and "sign-in-choices" in flags:
                # Only fixed UI variants. Do not output the underlying text.
                labels = " " + " ".join(b[0].strip(".,:?!") for b in boxes) + " "
                print("Settings navigation labels",
                      *(key for key, text in (("manual", " sign in manually "), ("device", " another apple device "),
                                              ("email", " email or phone "), ("password-copy", " password "),
                                              ("continue", " continue ")) if text in labels))
            if action == b"P" and "sign-in-choices" in flags:
                if registration:
                    page = "registration-link"
                    words = intro_words(boxes)
                    print("Settings registration wording",
                          "question" if " don t have " in words else "creation link" if " create " in words else "other")
                    if not row:
                        # Report only a fixed category, without row contents or positions.
                        if registration_barrier(registration_controls(boxes, *frame[:2])) == "verification-step":
                            anchors = ("another", "verify", "manually", "don't", "nearby", "enter", "bring", "identity")
                            # Fixed UI landmark order only. Never print positions or unknown words.
                            print("Settings registration layout", *(name for name in (
                                question_text(b[0]).strip(".,:") for b in sorted(boxes, key=lambda b: b[2]))
                                if name in anchors))
                            for key in ("another", "verify", "manually", "don't"):
                                matches = [b for b in boxes if question_text(b[0]).strip(".,:") == key]
                                print("Settings registration landmark", key,
                                      "unconfirmed" if len(matches) != 1 else
                                      "low confidence" if matches[0][5] < 80 else "recognized")
                            print("Settings registration context", *(mark.replace(" ", "-") for mark in (
                                "qr", "verify", "verification", "code", "scan", "enter", "passcode",
                                "another apple device", "one time", "six digit", "resend", "nearby",
                                "sign in and verify", "verify your", "verify your identity", "verify your account",
                                "verify this", "verify the", "to verify", "to sign in", "bring",
                                "enter your", "your password", "iphone", "ipad")
                                if " " + mark + " " in words))
                        first = [b for b in boxes if b[0].replace("’", "'") in ("don't", "create")]
                        print("Settings registration label",
                              "ambiguous" if len(first) != 1 else
                              "outside link area" if not .46 < first[0][2] / frame[1] < .95 else
                              "low confidence" if first[0][5] < 80 else
                              (registration_barrier(registration_controls(boxes, *frame[:2])) or "other controls")
                              if registration_link(boxes, *frame[:2], frame) else
                              "line geometry" if next((b for b in boxes if question_text(b[0]) == "account"
                                                       and b[2] > frame[1] * .46), None) else "word boundaries")
                    # Before navigating to the account setup screen, require
                    # two independent OCR passes on the same settled frame.
                    if row and frames.last == frame:
                        confirmed = (registration_candidate and registration_candidate[0] == frame
                                     and registration_candidate[2] != mode and all(
                                         abs(a - b) < .01 for a, b in zip(row, registration_candidate[1])))
                        registration_candidate = (frame, row, mode)
                        if not confirmed:
                            time.sleep(1)
                            continue
                    else:
                        registration_candidate = None
                print("Settings registration link" if registration else "Settings manual row",
                      "unconfirmed" if not row else
                      "stable" if frames.last == frame else "changing")
            if not row and page not in tapped and attempt < last and (
                    intro_flags(flags, False) or intro_flags(flags, True)
                    or "sign-in-choices" in flags and set(flags) <= {
                        "sign-in-choices", "sign-in", "account", "account-creation-link"}
                    or "settings-list" in flags and set(flags) <= {"settings-list", "sign-in", "account"}):
                # A sparse page and a modal may segment differently. Re-read
                # the next frame before giving up on a safe navigation row.
                time.sleep(1)
                continue
            # If content changed during OCR, wait for a settled page.
            if (row and page not in tapped and (attempt < last or action == b"I")
                    and not frames.closed and foreground(kernel, target)):
                if action == b"I" and slow_store:
                    # The software compositor can show a complete button
                    # while the welcome sheet is still animating.
                    time.sleep(3)
                    if frames.closed or not foreground(kernel, target):
                        return
                if frames.last == frame:
                    print(f"{name}  navigation", page)
                    tapped.add(page)
                    panel.touch(sock, 0, *row)
                    time.sleep(0.16 if action == b"I" and slow_store else 0.08)
                    panel.touch(sock, 2, *row)
                    time.sleep(5)
                    if action == b"I" and slow_store and frames.last and not frames.closed:
                        # Only compare the feature sheet, excluding the status bar.
                        # Report no pixels or user content from a possible alert.
                        after = frames.last
                        offset = frame[0] * 4 * (frame[1] // 10)
                        same = (after[:2] == frame[:2] and
                                memoryview(after[3])[offset:] == memoryview(frame[3])[offset:])
                        print("AppStore  sheet five seconds after Continue", "unchanged" if same else "changed")
                    if action == b"P" and page == ("registration-link" if registration else "sign-in-choices"):
                        observe_account_page(kernel, frames, frame, registration=registration)
                        return
                    button_candidate = None
                else:
                    time.sleep(1)
                continue
        pending = (action == b"I" and slow_store and frame and
                   store_launch_copy(flags, boxes, *frame[:2]))
        if (not pending and expected.intersection(flags)) or attempt == last:
            return
        if not wait_for(proc, 4 if slow_store else 7, lambda: not foreground(kernel, target)):
            continue
        return


def disposable_store():
    return all(os.getenv(k) == value for k, value in (
            ("IDROID_STORE_COMPOSITOR", "1"), ("IDROID_VERIFY_STORE", "1"),
            ("GITHUB_EVENT_NAME", "workflow_dispatch"), ("IDROID_TARGET", "local"),
            ("RUNNER_OS", "Linux"), ("RUNNER_ARCH", "ARM64")))


STORE_LINKS = {"IDROID_STORE_SEARCH": ("session-web-testflight", "TestFlight search"),
               "IDROID_STORE_PRODUCT": ("session-https-testflight", "TestFlight product"),
               "IDROID_STORE_APPS": ("session-https-apps", "Apps category")}


def first_store_link(kernel, frames):
    """Start the signed-out comparison only through one fixed public link."""
    selected = [value for key, value in STORE_LINKS.items() if os.getenv(key) == "1"]
    if not disposable_store() or len(selected) != 1:
        raise RuntimeError("Choose a single public link for a disposable store compositor session")
    state = kernel.parent / "root/private/var/idroid"
    name, label = selected[0]
    marker = state / name
    if (frames.closed or not foreground(kernel, b"-") or "AppStore" in processes(kernel)
            or any((state / flag).exists() or (state / flag).is_symlink() for flag, _ in STORE_LINKS.values())):
        raise RuntimeError("Expected Home before opening the store link")
    print("Store check  first launch through the public", label, "link")
    marker.touch(exist_ok=False)
    return marker


def launch(proc, kernel, sock, frames, name, action, registration=False, *, first_link=False):
    before = frames.count
    already = name in processes(kernel)
    marker = None
    if first_link:
        if name != "AppStore" or action != b"I" or already:
            raise RuntimeError("Expected a fresh App Store for the public link")
        marker = first_store_link(kernel, frames)
    else:
        command(kernel.parent, action)
    target = {b"T": b"I", b"M": b"I", b"G": b"I", b"H": b"U", b"O": b"U"}.get(action, action)
    active = wait_for(proc, 45, lambda: (marker is None or not marker.exists())
                      and foreground(kernel, target) and name in processes(kernel)
                      and frames.count > before)
    if active:
        time.sleep(5)
    running = name in processes(kernel)
    front = foreground(kernel, target)
    print(f"{name}  pre-existing={already}  running={running}  foreground={front}  new panel frames={frames.count - before}")
    if action == b"I":
        print(f"Settings retained on initial store presentation  {'Preferences' in processes(kernel)}")
    if active and front and running:
        observe_screen(proc, kernel, sock, frames, name, action, target, registration)
    settled = not frames.closed and name in processes(kernel) and foreground(kernel, target)
    print(f"{name}  still in foreground after page check={settled}")
    if action != b"P":
        print(f"Settings retained after {action.decode('ascii')}  {'Preferences' in processes(kernel)}")
    return active and running and front and settled


def signup_launch(proc, kernel, sock, frames):
    """Record a failed first launch even if reopening the public page recovers it."""
    if launch(proc, kernel, sock, frames, "MobileSafari", b"U"):
        return True
    if not frames.closed and "MobileSafari" not in processes(kernel) and not foreground(kernel, b"U"):
        # A first-run browser can quit before rendering. Never close it or
        # replace a live page. The retry just opens Apple's fixed public URL.
        print("MobileSafari  first account creation launch exited. Checking reopen once")
        recovered = launch(proc, kernel, sock, frames, "MobileSafari", b"U")
        print("MobileSafari  account creation reopen foreground", recovered)
    return False


def stage_probe(home, ipa="LaunchProbe-1.ipa"):
    if ipa not in iphone_trials.IPAS:
        raise ValueError("expected a test IPA")
    name = subprocess.check_output([
        "java", "-Xcheck:jni", "-Djava.library.path=build/session-tools", "-cp", "build/session-tools",
        "dev.idroid.panel.StageLaunchProbe", str(home), "build/guest/" + ipa,
    ], text=True).strip()
    if not re.fullmatch(r"[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f-]{36}", name):
        raise RuntimeError("invalid probe staging receipt")
    return name


def store_observation(mobile):
    """Only accept fixed, non-identifying results from our own probe."""
    data = mobile / "Containers/Data/Application"
    for report in data.glob("*/Documents/StoreProbe.json"):
        if not report.with_name("LaunchTrials.json").is_file() or report.is_symlink() or not report.is_file():
            continue
        try:
            with report.open("rb") as stream:
                raw = stream.read(1025)
            row = json.loads(raw) if len(raw) <= 1024 else None
        except (OSError, ValueError):
            continue
        if not isinstance(row, dict):
            continue
        local, storefront, product, garage = (row.get(k) for k in ("local", "storefront", "product", "garage"))
        allowed = (r"waiting|loaded|unavailable|other|(?:SKErrorDomain|NSURLErrorDomain|"
                   r"NSPOSIXErrorDomain|NSOSStatusErrorDomain|ASDErrorDomain|AMSErrorDomain|"
                   r"AKAuthenticationError) -?[0-9]{1,8}")
        if (not isinstance(local, str) or not re.fullmatch(r"ok|waiting|different|(?:add|read|delete) -?[0-9]{1,8}", local)
                or storefront not in ("waiting", "available", "unavailable")
                or any(not isinstance(s, str) or not re.fullmatch(allowed, s) for s in (product, garage))):
            continue
        return local, storefront, product, row.get("presented") is True and product == "loaded", garage
    return "waiting", "waiting", "waiting", False, "waiting"


def observe_product(proc, kernel, frames, mobile):
    def resolved():
        local, storefront, product, presented, garage = store_observation(mobile)
        return ("waiting" not in (local, storefront, product, garage) and (presented or product != "loaded")
                or "Runner" not in processes(kernel))
    wait_for(proc, 50, resolved)
    local, storefront, product, presented, garage = store_observation(mobile)
    print("LaunchProbe  app-local Keychain", local)
    print("LaunchProbe  StoreKit storefront", storefront)
    print("LaunchProbe  StoreKit TestFlight product", product, "presented" if presented else "no-presentation")
    print("LaunchProbe  StoreKit GarageBand product", garage)
    if presented and foreground(kernel, b"L"):
        time.sleep(4)
        frame = frames.last
        flags = panel_flags(b"T", frame)
        print("LaunchProbe  StoreKit visible markers", *(flags or ("none-recognized",)))
        if "welcome-text" in flags or "whats-new-text" in flags:
            for markers in store_regions(frame):
                print("LaunchProbe  StoreKit section", *markers)


def audio_signal(pcm, bits, *, threshold=.01):
    """Measure the known 997 Hz calibration signal on the private CI speaker link."""
    if bits not in (16, 32) or len(pcm) % (bits // 4):
        return "invalid"
    scale = 1.0 if bits == 32 else 32768.0
    frames = struct.iter_unpack("<ff" if bits == 32 else "<hh", pcm)
    first = last = None
    previous = 0
    crossings, stereo, loud = [], 0, 0
    quiet, silences = 0, []
    floor = scale / 32768
    for i, (l, r) in enumerate(frames):
        if not math.isfinite(l) or not math.isfinite(r):
            return "invalid"
        # An irregular cycle need not mean that samples were missing.
        # Count at least 2 ms of digital silence in both channels. Keep
        # padding outside the audible part of the tone out of the count.
        if first is not None and abs(l) <= floor and abs(r) <= floor:
            quiet += 1
        else:
            if quiet >= 96:
                silences.append((i, quiet))
            quiet = 0
        if abs(l) > threshold * scale:
            if first is None:
                first = i
            last = i
            loud += 1
            if abs(r + .5 * l) < .06 * abs(l):
                stereo += 1
        if previous <= 0 < l:
            crossings.append(i)
        previous = l
    if first is None or last - first < 4800:
        return "silent or too short"
    cycles = [x for x in crossings if first + 2400 <= x <= last - 2400]
    if len(cycles) < 2:
        return "no cycles"
    duration = (last - first) / 48000
    hz = (len(cycles) - 1) * 48000 / (cycles[-1] - cycles[0])
    irregular = sum(abs((b - a) - 48000 / 997) > 3 for a, b in zip(cycles, cycles[1:]))
    gaps = [length for end, length in silences if end <= last]
    ok = 1.90 < duration < 2.1 and abs(hz - 997) < 2 and not irregular and not gaps and stereo > .95 * loud
    return (f"{'ok' if ok else 'unexpected'}  {duration:.3f} s  {hz:.1f} Hz  "
            f"{irregular} irregular cycles  {len(gaps)} silent intervals  "
            f"longest {max(gaps, default=0) / 48:.2f} ms  stereo {stereo / loud:.1%}  {bits} bit")


def tone_components(pcm, bits, *frequency):
    """Complex amplitudes over the central second of a generated speaker test."""
    size = bits // 4
    if bits not in (16, 32) or len(pcm) % size or len(pcm) < 48000 * size:
        return None
    # An exact one-second window excludes fades. Both tones have an integral
    # number of cycles in the window, so their Fourier components are orthogonal.
    middle = len(pcm) // size // 2
    data = pcm[(middle - 24000) * size:(middle + 24000) * size]
    pairs = list(struct.iter_unpack("<ff" if bits == 32 else "<hh", data))
    scale = 1.0 if bits == 32 else 32768.0
    if any(not math.isfinite(value) for frame in pairs for value in frame):
        return "invalid"

    def levels(hz):
        a = b = 0j
        for i, (left, right) in enumerate(pairs):
            angle = (2 * math.pi * hz / 48000) * i
            weight = complex(math.cos(angle), -math.sin(angle))
            a += weight * left
            b += weight * right
        return a / (scale * 24000), b / (scale * 24000)

    return tuple(levels(hz) for hz in frequency)


def calibration_balance(pcm, bits):
    """Distinguish unequal gain from a phase error. The expected right channel is -L/2."""
    components = tone_components(pcm, bits, 997)
    if not components or components == "invalid":
        return "unavailable"
    (left, right), = components
    if min(abs(left), abs(right)) < .0001:
        return "missing channel"
    relative = right / (-.5 * left)
    phase = abs(math.degrees(math.atan2(relative.imag, relative.real)))
    gain = 20 * math.log10(abs(relative))
    return f"R gain error {gain:+.1f} dB  phase error {phase:.1f} degrees"


def stereo_layout(pcm, bits):
    """Measure channel separation with the two independent, simultaneous test tones."""
    components = tone_components(pcm, bits, 997, 1499)
    if not components or components == "invalid":
        return components or "unavailable"

    (ll, lr), (rl, rr) = (map(abs, pair) for pair in components)
    if min(max(ll, lr), max(rl, rr)) < .001:
        return "missing tone"
    left = 20 * math.log10(max(ll, 1e-8) / max(lr, 1e-8))
    right = 20 * math.log10(max(rr, 1e-8) / max(rl, 1e-8))
    if min(left, right) >= 12:
        label = "separated"
    elif max(left, right) <= -12:
        label = "reversed"
    elif max(abs(left), abs(right)) < 1:
        label = "equal levels"
    else:
        label = "mixed"
    return f"{label}  L {left:.1f} dB  R {right:.1f} dB"


def calibration_result(pcm, bits):
    """Read the two test sections independently without trimming a dropout."""
    size = bits // 4
    if bits not in (16, 32) or len(pcm) % size:
        return "invalid"
    scale = 1.0 if bits == 32 else 32768.0
    fmt = "<ff" if bits == 32 else "<hh"
    # Measurement mode can bypass the speaker's gain as well as its
    # crossfeed. Keep the original level requirement for a normal pass.
    # If neither tone reaches it, report the quieter signal separately.
    def onset(level):
        frames = struct.iter_unpack(fmt, pcm)
        return next((i for i, (l, _) in enumerate(frames) if abs(l) > level * scale), None)
    start = onset(.01)
    quiet = start is None
    if quiet:
        start = onset(.001)
        if start is None:
            return audio_signal(pcm, bits) + "  independent tones unavailable"
    # Place the cut in the 500 ms silent interval. Leave enough room for
    # the device's internal DSP to settle at both ends of the second tone.
    first = pcm[:(start + 108000) * size]
    active = pcm[start * size:(start + 96000) * size]
    second = pcm[(start + 120000) * size:(start + 216000) * size]
    result = audio_signal(first, bits, threshold=.001 if quiet else .01)
    if quiet and result != "invalid":
        peak = max(abs(l) for l, _ in struct.iter_unpack(fmt, first)) / scale
        result = f"low level  L peak {20 * math.log10(peak):.1f} dBFS  " + result
    return result + "  " + calibration_balance(active, bits) + "  independent tones " + stereo_layout(second, bits)


def speaker(address):
    # Active only on a disposable test root. Never save audio.
    deadline = time.monotonic() + 14
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
        client.settimeout(1)
        while True:
            try:
                client.connect(str(address))
                break
            except (FileNotFoundError, ConnectionRefusedError):
                if time.monotonic() >= deadline:
                    return "no audio service"
                time.sleep(.05)
        client.settimeout(3)
        magic, rate, channels, bits = struct.unpack("<4I", panel.recv_exact(client, 16))
        if (magic, rate, channels) != (panel.AUDIO, 48000, 2) or bits not in (16, 32):
            return "invalid format"
        pcm = bytearray()
        limit = 7 * rate * channels * (bits // 8)
        while len(pcm) < limit and time.monotonic() < deadline:
            client.settimeout(min(3, max(.1, deadline - time.monotonic())))
            try:
                chunk = client.recv(min(65536, limit - len(pcm)))
            except socket.timeout:
                # The route can go idle before the app starts playback.
                # Keep listening until the bounded capture window expires.
                continue
            if not chunk:
                break
            pcm.extend(chunk)
        frame = bits // 4
        return calibration_result(pcm[:len(pcm) // frame * frame], bits) + f"  {len(pcm) // frame} frames"


def audio_stage(mobile, mixer=False, number=1):
    name = "AudioMix.txt" if mixer else "AudioProbe.txt"
    allowed = ((b"preserved", b"changed", b"unavailable") if mixer else
               (b"file", b"session", b"engine", b"playing", b"finished"))
    return audio_status(mobile, name, allowed, number)


def audio_route(mobile, number=1):
    return audio_status(mobile, "AudioRoute.txt",
                        (b"speaker", b"headphones", b"usb", b"line", b"other", b"none", b"receiver"), number)


def audio_records(mobile, name, number):
    if number not in (1, 2, 3):
        return
    if number != 1:
        name = name.removesuffix(".txt") + f"-{number}.txt"
    for path in (mobile / "Containers/Data/Application").glob("*/Documents/" + name):
        if not path.with_name("LaunchTrials.json").is_file() or path.is_symlink() or not path.is_file():
            continue
        try:
            with path.open("rb") as stream:
                data = stream.read(24)
        except OSError:
            continue
        yield data


def audio_status(mobile, name, allowed, number=1):
    for stage in audio_records(mobile, name, number):
        if stage in allowed:
            return stage.decode("ascii")
    return "unavailable"


def audio_timing(mobile, number):
    for data in audio_records(mobile, "AudioTiming.txt", number):
        if re.fullmatch(rb"[0-9]{1,3} [0-9]{1,6} [0-9]{1,4} [0-9]{1,4}", data):
            volume, rate, frames, latency = map(int, data.split())
            if volume <= 100 and 0 < rate <= 192000 and 0 < frames <= 8192 and latency <= 1000:
                return (f"volume {volume}%  {rate} Hz  I/O {frames} frames  "
                        f"reported latency {latency} ms")
    return "unavailable"


def audio_buffer_request(mobile, number):
    if number == 3:
        result = audio_status(mobile, "AudioBuffer.txt", (b"accepted", b"rejected"), number)
        return "256 frames at 48 kHz " + result
    return audio_status(mobile, "AudioBuffer.txt", (b"automatic",), number)


def install_probe(proc, kernel, job, name, bundle):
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
            raise RuntimeError("guest installer rejected " + name)
        return result == b"installed\n" + bundle
    if not wait_for(proc, 60, installed):
        raise RuntimeError("no installation receipt for " + name)
    print(name, " installed through the iOS inbox")
    apps = list((var / "containers/Bundle/Application").glob("*/" + name + ".app"))
    if len(apps) != 1:
        raise RuntimeError("expected one installed " + name)
    return apps[0]


def home_button(proc, kernel, sock, timeout=6):
    # Give SpringBoard its normal Home transition after a store product sheet.
    for down in (1, 0):
        sock.sendall(struct.pack("<5I", panel.KEY, 0x0C, 0x40, down, 0))
        time.sleep(0.08)
    wait_for(proc, timeout, lambda: foreground(kernel, b"-"))
    time.sleep(1)


def developer_states(path, length):
    if path.is_file() and not path.is_symlink():
        try:
            with path.open("rb") as stream:
                raw = stream.read(length + 1)
            if len(raw) == length and all(c in b"+-" for c in raw):
                return raw.decode("ascii")
        except OSError:
            pass
    return "?" * length


def developer_results(mobile):
    for view in (mobile / "Containers/Data/Application").glob("*/Documents/DevProbe-view"):
        states = []
        for key, length in (("view", 1), ("store", 1), ("local", 3), ("cameras", 3),
                            ("metal", 1), ("clear", 1), ("draw", 1)):
            states.append(developer_states(view.with_name("DevProbe-" + key), length))
        if states[0] == "+":
            return "".join(states)
    return "?" * 11


def previous_session(var):
    docs = var / "mobile/Containers/Data/Application"
    matches = list(docs.glob("*/Documents/DevProbe-previous"))
    if len(matches) != 1:
        return "??"
    return developer_states(matches[0], 2)


def developer_documents(var):
    root = var / "mobile/Containers/Data/Application"
    matches = list(root.glob("*/Documents/DevProbe-view"))
    if len(matches) != 1:
        return None
    view = matches[0]
    if view.parent.is_symlink() or view.parent.parent.is_symlink() or developer_states(view, 1) != "+":
        return None
    return view.parent


def document_markers(proc, kernel, frames, app, code, start):
    # The document manager can appear before its provider is ready. Track
    # first results and later availability separately. Never select a file.
    front = wait_for(proc, 20, lambda: foreground(kernel, code) and frames.count > start)
    print(app, " foreground with new frames", front)
    if not front:
        return
    for label, delay in (("initial", 4), ("settled", 15)):
        if wait_for(proc, delay, lambda: frames.closed or not foreground(kernel, code)):
            print(app, " left foreground")
            return
        frame = frames.last
        flags = set(panel_flags(b"F", frame))
        flags.update(read_panel(b"F", frame, "6")[0])
        print(app, label, *(sorted(flags) or ("none-recognized",)))


def browse_project(proc, kernel, frames, docs):
    # The app resolves only its existing Track 1.caf. Do not open a
    # document from a URL returned to the host, or log a URL or file name.
    status, result = docs / "DevProbe-browser", docs / "DevProbe-revealed"
    trigger = docs / "DevProbe-browse"
    track = docs / "DevProbe-track"
    if any(os.path.lexists(path) for path in (status, result, trigger, track)):
        print("Browser  stale markers")
        return
    before = frames.count
    trigger.touch(exist_ok=False)
    wait_for(proc, 10, lambda: developer_states(status, 1) != "?" or not foreground(kernel, b"D"))
    state = developer_states(status, 1)
    print("Browser  visible controller", STATUS[state])
    if state != "+":
        progress = developer_states(docs / "DevProbe-browser-presenter", 4)
        if "?" not in progress:
            for name, flag in zip(("active scene", "key window", "root controller", "no modal"), progress):
                print("Browser  " + name, STATUS[flag])
        return
    document_markers(proc, kernel, frames, "Browser", b"D", before)
    success, same = developer_states(result, 2)
    print("Browser  reveal completed", STATUS[success])
    print("Browser  same location", STATUS[same] if success == "+" else STATUS["?"])
    if success == same == "+":
        wait_for(proc, 5, lambda: developer_states(track, 3) != "???" or not foreground(kernel, b"D"))
        opened, valid, closed = developer_states(track, 3)
        print("Browser  UIDocument open", STATUS[opened], "CAF data", STATUS[valid], "close", STATUS[closed])


def check_instrument(proc, docs, reboot):
    marker = docs / ("DevProbe-sampler-reopened" if reboot else "DevProbe-sampler")
    trigger = docs / ("DevProbe-replay" if reboot else "DevProbe-play")
    if os.path.lexists(marker) or os.path.lexists(trigger):
        print("DevProbe  instrument  previous result ignored")
        return
    trigger.touch(exist_ok=False)
    wait_for(proc, 20, lambda: developer_states(marker, 3) != "???")
    load, silence, signal = developer_states(marker, 3)
    print("DevProbe  instrument", "after reboot" if reboot else "on first launch",
          "sample load", STATUS[load], "idle silence", STATUS[silence], "MIDI response", STATUS[signal])


def document_session(proc, kernel, frames, reboot=False):
    var = kernel.parent / "root/private/var"
    docs = developer_documents(var)
    if docs is None:
        print("DevProbe  no unique Documents directory")
        return
    path = docs / ("DevProbe-reread" if reboot else "DevProbe-read")
    wait_for(proc, 25, lambda: developer_states(path, 2) != "??"
             or not reboot and developer_states(docs / "DevProbe-written", 1) == "-")
    read, timing = developer_states(path, 2)
    if not reboot:
        print("DevProbe  coordinated project write", STATUS[developer_states(docs / "DevProbe-written", 1)])
    print("DevProbe  16 stereo file reads", "after reboot" if reboot else "on first launch", STATUS[read])
    if read == "+":
        print("DevProbe  coordinated read within five seconds", STATUS[timing])
        mix = docs / ("DevProbe-remix" if reboot else "DevProbe-mix")
        wait_for(proc, 20, lambda: developer_states(mix, 3) != "???")
        stages = developer_states(mix, 3)
        print("DevProbe  16-track offline mix", "after reboot" if reboot else "on first launch",
              "engine", STATUS[stages[0]], "export", STATUS[stages[1]], "stereo samples", STATUS[stages[2]])
        if frames is not None and stages == "+++" and foreground(kernel, b"D"):
            check_instrument(proc, docs, reboot)
    if reboot:
        if frames is not None and read == "+" and foreground(kernel, b"D"):
            browse_project(proc, kernel, frames, docs)
        return
    if not foreground(kernel, b"D"):
        return
    start = frames.count
    (docs / "DevProbe-open").touch(exist_ok=False)
    picker = docs / "DevProbe-picker"
    wait_for(proc, 20, lambda: developer_states(picker, 1) != "?")
    print("DevProbe  presented document picker", STATUS[developer_states(picker, 1)])
    document_markers(proc, kernel, frames, "Picker", b"D", start)
    start = frames.count
    (var / "idroid/session-files").touch(exist_ok=False)
    document_markers(proc, kernel, frames, "Files", b"F", start)
    registered, opened = developer_states(var / "idroid/session-files-launch", 2)
    print("Files  registration", STATUS[registered], " launch request", STATUS[opened])


def camera_style_row(flags, boxes, width, height):
    """The optional style picker on a fresh synthetic Camera, never a permission alert."""
    if not {"look", "photographic", "styles", "set-up-later"} <= set(flags):
        return None
    if set(flags) - {"choose", "look", "photographic", "styles", "set-up-later", "photo", "camera"}:
        return None
    words = intro_words(boxes)
    if " photographic styles " not in words or " look " not in words or other_permission(words):
        return None
    if len(re.findall(r"\bset up later\b", words)) != 1 or any(" " + part + " " in words for part in (
            "allow", "permission", "access", "location", "microphone", "agree", "accept", "terms",
            "tracking", "consent", "settings", "share", "sign in", "account", "password", "continue")):
        return None
    hits = list(row_positions(boxes, width, height, ("set", "up", "later"), .57, .965, minimum=85))
    return hits[0] if len(hits) == 1 and .36 < hits[0][0] < .64 else None


def defer_camera_styles(kernel, frames):
    frame = frames.last
    if not frame or frames.closed or not foreground(kernel, b"C"):
        return False
    readings = [read_panel(b"C", frame, mode) for mode in ("11", "red")]
    flags = set().union(*(f for f, _ in readings))
    print("Camera  visible markers", *(sorted(flags) or ("none-recognized",)))
    # Every read can veto a touch. Two full reads of the sheet must
    # independently agree on its title and one centered Set Up Later.
    a, b = (camera_style_row(flags, boxes, *frame[:2]) for _, boxes in readings)
    if (not iphone_store.matching_point(a, b)
            or frames.closed or frames.last != frame or not foreground(kernel, b"C")):
        return False
    print("Camera  defer optional Photographic Styles setup")
    panel.touch(frames.sock, 0, *a)
    time.sleep(.08)
    panel.touch(frames.sock, 2, *a)
    return True


def other_permission(words):
    return any(" " + word + " " in words for word in (
        "microphone", "location", "account", "sign in", "buy", "install", "payment",
        "agree", "accept", "network", "contacts", "tracking", "terms", "share", "notifications",
        "verification", "password", "passcode", "library", "once", "while using", "photos", "record audio"))


def pattern_permission(boxes, width, height):
    """Only our fixture's prompt on the opt-in, synthetic camera guest."""
    return pattern_controls(boxes, width, height)[0]


def pattern_controls(boxes, width, height):
    """Return a tap target or a fixed diagnostic without reporting any screen text."""
    words = intro_words(boxes)
    if ((" cameraprobe " not in words and " camera probe " not in words)
            or " synthetic camera test pattern " not in words
            or " access " not in words or " don t allow " not in words or
            other_permission(words)):
        return None, "purpose-unconfirmed"
    labels = [(question_text(b[0]).strip(".,:!"), *b[1:]) for b in boxes]
    left = list(row_positions(labels, width, height, ("don't", "allow"), .30, .88, minimum=85))
    if len(left) != 1:
        return None, "negative-button-unconfirmed"
    x, y = left[0]
    options = []
    for i, b in enumerate(labels):
        if b[0] not in ("allow", "ok") or (i and labels[i-1][0] == "don't"):
            continue
        # A question beginning "Allow CameraProbe to access your camera?"
        # contains a third Allow above both buttons. Only exclude that
        # precise heading, with an independent positive choice still required.
        if (b[0] == "allow" and b[2] / height < y - .10 and
                intro_words(boxes[i:i+9]).startswith((" allow cameraprobe to access your camera ",
                                                      " allow camera probe to access your camera "))):
            continue
        if b[5] < 90 or not .009 < b[4] / height < .048:
            return None, "positive-button-unreadable"
        bx, by = iphone_store.center(b, width, height)
        right = .16 < x < .46 and .54 < bx < .84 and abs(y - by) < .01
        stacked = .39 < x < .61 and abs(x - bx) < .04 and .035 < abs(y - by) < .11
        if not .3 < by < .88 or not (right or stacked):
            return None, "button-position-unconfirmed"
        options.append((bx, by))
    if len(options) != 1:
        return None, "extra-button" if options else "missing-button"
    return options[0], "matched"


def pattern_prompt(frame, mode):
    width, height, _, rgba = frame
    if width < 320 or height < 600 or len(rgba) != 4 * width * height or len(rgba) > panel.MAX_FRAME_BYTES:
        return None
    if mode not in ("11", "6"):
        return None

    def conflicting(flags, boxes):
        return other_permission(intro_words(boxes)) or set(flags).intersection(
            ("ocr-unavailable", "ocr-error", "privacy-prompt", "terms-text", "sign-in-error"))

    # Mask neither conflicts nor permissions for other resources with a
    # tighter crop. Each reading must independently identify this fixture,
    # the full purpose string and both choices on the same system dialog.
    flags, boxes = read_panel(b"C", frame, mode)
    if conflicting(flags, boxes):
        print("CameraProbe  conflicting permission or unreadable frame")
        return None
    point, status = pattern_controls(boxes, width, height)
    # With translucent panels the sparse pass can omit the purpose line,
    # while the green block pass can join the words on the negative button.
    # Keep the fallback readings independent and never combine partial text.
    readings = (((width // 14, height // 6, 0, "11"), (0, 0, 0, "6")) if mode == "11" else
                ((width // 10, height // 5, 1, "6"), (width // 9, height // 4, 1, "6")))
    for side, top, channel, segmentation in readings:
        if point or status not in ("purpose-unconfirmed", "negative-button-unconfirmed"):
            break
        gray = b"".join(rgba[4 * (width * y + side) + channel:4 * (width * (y + 1) - side):4]
                        for y in range(top, height - top))
        flags, parts = recognize(b"C", width - 2 * side, height - 2 * top, gray, segmentation)
        boxes = [(s, x + side, y + top, w, h, confidence) for s, x, y, w, h, confidence in parts]
        if conflicting(flags, boxes):
            print("CameraProbe  conflicting permission or unreadable crop")
            return None
        point, status = pattern_controls(boxes, width, height)
    words = intro_words(boxes)
    print("CameraProbe  synthetic prompt", *(token.replace(" ", "-") for token in (
        "cameraprobe", "camera probe", "synthetic", "camera", "pattern", "synthetic camera test pattern",
        "access", "don t allow", "allow", "ok", "microphone", "location", "use your camera",
        "would like", "your camera", "allow cameraprobe", "allow camera probe")
        if " " + token + " " in words), status)
    return point


def capture_issues(doc):
    """Only allow the test fixture's numeric domain codes, never a localized description."""
    for name in ("error", "underlying", "interrupted", "dataError", "dataUnderlying",
                 "photoError", "photoUnderlying"):
        path = doc / ("CameraProbe-" + name)
        if not path.is_file() or path.is_symlink():
            continue
        try:
            with path.open("rb") as stream:
                value = stream.read(20)
        except OSError:
            continue
        if value == b"other":
            yield name, "other"
        elif name == "interrupted":
            if re.fullmatch(rb"[0-9]{1,2}", value):
                yield name, str(int(value))
        elif result := re.fullmatch(rb"(av|os|posix) (-?[0-9]{1,10})", value):
            if -(1 << 31) <= int(result[2]) < (1 << 31):
                yield name, result[1].decode("ascii") + " " + str(int(result[2]))


def compare_capture(result, issues):
    """A single data-only control for the observed synthetic startup error."""
    return (all(result(name) == "+" for name in ("allowed", "configuration", "foreground", "enabled"))
            and result("frames") == "?" and result("background") == "?" and result("interruption") == "-"
            and issues in ({"error": "av -11800", "underlying": "os -12787"},
                           {"error": "av -11800", "underlying": "os -12780"}))


def capture_probe(proc, kernel, frames, camera):
    """Check the production sideload path and AVFoundation with a private synthetic source."""
    home = kernel.parent
    if (os.getenv("GITHUB_EVENT_NAME") != "workflow_dispatch" or os.getenv("IDROID_TARGET") != "local"
            or os.getenv("IDROID_CAMERA_PROBE") != "1" or os.getenv("IDROID_SESSION_GPU") != "1"
            or os.getenv("RUNNER_OS") != "Linux" or os.getenv("RUNNER_ARCH") != "ARM64"
            or not isinstance(camera, iphone_camera.Camera) or camera.path != home / "camera.sock"
            or not camera.path.is_socket()):
        raise RuntimeError("CameraProbe requires the software camera on the disposable ARM64 guest")
    lens = os.getenv("IDROID_CAMERA_LENS", "back")
    if lens not in ("back", "front", "ultra-wide") or camera.still and lens != "back":
        raise RuntimeError("CameraProbe requires a known synthetic lens")
    var = home / "root/private/var"
    state = var / "idroid"
    apps = var / "mobile/Containers/Data/Application"
    ready = "*/Documents/CameraProbe-ready"
    if list(apps.glob(ready)):
        raise RuntimeError("CameraProbe requires a clean guest")
    job = stage_probe(home, "CameraProbe.ipa")
    install_probe(proc, kernel, job, "CameraProbe", b"dev.idroid.tests.camera")
    home_button(proc, kernel, frames.sock)
    (state / "session-capture-app").touch(exist_ok=False)
    if not wait_for(proc, 45, lambda: foreground(kernel, b"Q") and list(apps.glob(ready))):
        print("CameraProbe  no ready signal after launch")
        return False
    markers = list(apps.glob(ready))
    if (len(markers) != 1 or developer_states(markers[0], 1) != "+" or
            developer_states(state / "session-capture-app-launch", 2) != "++"):
        print("CameraProbe  fresh installation not confirmed")
        return False
    doc = markers[0].parent
    def result(name):
        return developer_states(doc / ("CameraProbe-" + name), 1)

    def active():
        return not frames.closed and foreground(kernel, b"Q")

    print("CameraProbe  requested lens", lens)
    before = camera.frames[lens]
    stills = camera.stills[lens]
    if lens != "back":
        (doc / ("CameraProbe-" + lens)).touch(exist_ok=False)
    if camera.still:
        (doc / "CameraProbe-photo").touch(exist_ok=False)
    if camera.full_hd:
        print("CameraProbe  testing a 1920 x 1080 source, session and video output")
        (doc / "CameraProbe-fullHD").touch(exist_ok=False)
    print("CameraProbe  provider before request", *camera_stages(state / "session-capture"))
    (doc / "CameraProbe-start").touch(exist_ok=False)
    wait_for(proc, 25, lambda: result("requested") == "+" or not active())
    for _ in range(3):
        if result("requested") != "+" or result("allowed") != "?" or not active():
            break
        time.sleep(2)
        frame = frames.last
        if not frame:
            break
        points = [pattern_prompt(frame, mode) for mode in ("11", "6")]
        if (iphone_store.matching_point(*points) and frame == frames.last and active() and
                result("allowed") == "?"):
            print("CameraProbe  allow the synthetic camera test pattern")
            panel.touch(frames.sock, 0, *points[0])
            time.sleep(.08)
            panel.touch(frames.sock, 2, *points[0])
            break
    wait_for(proc, 8, lambda: result("allowed") != "?" or not active())
    if result("allowed") == "+":
        wait_for(proc, 40, lambda: result("frames") != "?" or result("configuration") == "-" or not active() or
                 compare_capture(result, dict(capture_issues(doc))))
    stages = ("ready", "requested", "allowed", "lens", "configuration", "running", "frames")
    if camera.full_hd:
        stages += ("activeHD",)
    if camera.still:
        if result("running") == "+" and active():
            wait_for(proc, 30, lambda: result("photoDecoded") != "?" or not active())
        stages += ("shutter", "photoProcessed", "photoEncoded", "photoDecoded")
    for stage in (*stages, "foreground", "enabled", "active", "started", "background", "interruption"):
        print("CameraProbe ", stage, STATUS[result(stage)])
    for name, value in capture_issues(doc):
        print("CameraProbe  session", name, value)
    delta = camera.frames[lens] - before
    print("CameraProbe  simulated frames sent", delta)
    verified = active() and delta >= 5 and all(result(stage) == "+" for stage in stages)
    if camera.still:
        sent = camera.stills[lens] - stills
        print("CameraProbe  simulated stills sent", sent)
        verified = verified and sent == 1
    print("CameraProbe  provider before comparison", *camera_stages(state / "session-capture"))
    if not camera.still and not delta and active() and compare_capture(result, dict(capture_issues(doc))):
        (doc / "CameraProbe-compare").touch(exist_ok=False)
        wait_for(proc, 30, lambda: result("dataFrames") != "?" or not active() or
                 "dataUnderlying" in dict(capture_issues(doc)))
        for stage in ("dataReady", "dataStarted", "dataRunning", "dataFrames"):
            print("CameraProbe  without preview", stage, STATUS[result(stage)])
        for name, value in capture_issues(doc):
            if name.startswith("data"):
                print("CameraProbe  without preview", name, value)
        print("CameraProbe  without preview simulated frames sent", camera.frames[lens] - before)
        print("CameraProbe  provider without preview", *camera_stages(state / "session-capture"))
    return verified


def camera_session(proc, kernel, frames, camera):
    # Only the offscreen test runs this. A foreground app and a working
    # stream do not imply the preview layer actually showed the pixels.
    home = kernel.parent
    state = home / "root/private/var/idroid"
    seen = set()
    # The separate third-party consumer may already have processed both
    # phases. Count frames for the system app from its own launch only.
    camera.sent.clear()
    prior_frames = camera.frames.copy()
    prior_connections = camera.connections.copy()
    before = frames.count
    (state / "session-camera").touch(exist_ok=False)
    active = wait_for(proc, 30, lambda: foreground(kernel, b"C") and frames.count > before)
    registered, requested = developer_states(state / "session-camera-launch", 2)
    print("Camera  registration", STATUS[registered], " launch request", STATUS[requested],
          " foreground", active)
    if active:
        def changed():
            if frames.closed or not foreground(kernel, b"C"):
                return True
            phase = iphone_camera.viewfinder_phase(frames.last)
            if phase is not None and camera.sent:
                seen.add(phase)
            return len(seen) == 2 and len(camera.sent) == 2
        if not wait_for(proc, 15, changed):
            # Camera can already be streaming behind Photographic Styles.
            # Freeze only the generated pattern for a stable screen read.
            camera.hold_chart.set()
            try:
                time.sleep(1)
                deferred = defer_camera_styles(kernel, frames)
            finally:
                camera.hold_chart.clear()
            if deferred:
                seen.clear()
                camera.sent.clear()
            wait_for(proc, 35 if deferred else 20, changed)
        front = not frames.closed and foreground(kernel, b"C")
        print("Camera  still foreground", front, " panel updates", frames.count - before)
        if front and len(seen) < 2:
            # Detect first-launch prompts. Do not grant any permissions.
            frame = frames.last
            flags = set(panel_flags(b"C", frame))
            flags.update(read_panel(b"C", frame, "6")[0])
            print("Camera  visible markers", *(sorted(flags) or ("none-recognized",)))
    for lens in ("back", "ultra-wide", "front", "zoom", "other"):
        print("Camera  new connections", lens, camera.connections[lens] - prior_connections[lens])
    for lens in ("back", "ultra-wide", "front"):
        print("Camera  simulated preview frames", lens, camera.frames[lens] - prior_frames[lens])
    passed = active and len(seen) == len(camera.sent) == 2
    print("Camera  changing viewfinder pattern", "verified" if passed else "unconfirmed")
    return passed


def storefront_sample(proc, docs, reboot):
    """Only the availability of the two APIs for this launch, never the storefront ID."""
    name = "DevProbe-restarted-storefront" if reboot else "DevProbe-storefront"
    def read():
        return developer_states(docs / name, 4) if docs else "????"
    if docs:
        wait_for(proc, 8, lambda: "?" not in read())
    initial, modern, after, settled = read()
    print("DevProbe  storefront availability  payment queue", STATUS[initial],
          "StoreKit 2", STATUS[modern], "queue after", STATUS[after],
          "queue after 3s", STATUS[settled])


def app_platform(docs, reboot):
    def read(name, length):
        return developer_states(docs / ("DevProbe-" + name), length) if docs else "?" * length
    flags = read("platform", 9)
    for title, flag in zip(("iPhone 14 machine", "iOS", "iPhone model", "phone idiom",
                            "outside Catalyst", "outside iOS on Mac", "3x scale"), flags):
        print("DevProbe  platform", title, STATUS[flag])
    standard = reboot or os.getenv("IDROID_STORE_IPHONE14") == "1"
    print("DevProbe  platform expected points", STATUS[flags[8 if standard else 7]])
    for title, flag in zip(("machine", "board", "product", "target", "OS release", "OS components",
                            "processor counts", "memory present"), read("profile", 8)):
        print("DevProbe  public profile", title, STATUS[flag])
    request = read("request", 2)
    print("DevProbe  Apple ID request created", STATUS[request[0]], "empty scopes", STATUS[request[1]])
    print("DevProbe  network path", route_summary(read("restarted-network" if reboot else "network", 9)))
    if not reboot:
        # The WebKit result can arrive after the other first-launch checks.
        for title, flag in zip(("iPhone platform", "iPhone user agent", "touch", "JavaScript"), read("webkit", 4)):
            print("DevProbe  local WebKit", title, STATUS[flag])


def reopen_developer(proc, kernel, frames):
    # Launch what was registered before the reboot, without requesting
    # another install or passing any stored credentials through the host.
    var = kernel.parent / "root/private/var"
    if previous_session(var) != "--":
        raise RuntimeError("expected a fresh marker from the first launch")
    before = frames.count
    (var / "idroid/session-dev").touch(exist_ok=False)
    opened = wait_for(proc, 60, lambda: foreground(kernel, b"D") and frames.count > before
                      and previous_session(var) != "--")
    flags = previous_session(var)
    print("DevProbe  after reboot  registered app in foreground", opened)
    print("DevProbe  after reboot  app preferences", STATUS[flags[0]])
    print("DevProbe  after reboot  existing local Keychain marker", STATUS[flags[1]])
    docs = developer_documents(var)
    app_platform(docs, True)
    storefront_sample(proc, docs, True)
    if not opened or flags != "++":
        raise RuntimeError("application registration, preferences or local Keychain lost on reboot")


def developer_session(proc, kernel, sock, frames, job):
    var = kernel.parent / "root/private/var"
    install_probe(proc, kernel, job, "DevProbe", b"dev.idroid.tests.developer")
    home_button(proc, kernel, sock)
    before = frames.count
    (var / "idroid/session-dev").touch(exist_ok=False)
    mobile = var / "mobile"
    active = wait_for(proc, 45, lambda: foreground(kernel, b"D") and frames.count > before
                      and developer_results(mobile).startswith("+"))
    if active:
        wait_for(proc, 60, lambda: "?" not in developer_results(mobile))
    flags = developer_results(mobile)
    print("DevProbe  SwiftUI foreground", active)
    docs = developer_documents(var)
    if docs:
        wait_for(proc, 12, lambda: developer_states(docs / "DevProbe-webkit", 4) != "????")
    app_platform(docs, False)
    storefront_sample(proc, docs, False)
    resources = developer_states(docs / "DevProbe-resources", 5) if docs else "?????"
    for title, result in zip(("asset catalog present", "catalog @3x", "catalog @2x", "loose PNG @3x",
                              "unavailable image returns nil"), resources):
        print("DevProbe  " + title, STATUS[result])
    profile = developer_states(docs / "DevProbe-camera-profile", 4) if docs else "????"
    print("DevProbe  back camera connected", STATUS[profile[0]], " VGA or larger at 30 fps", STATUS[profile[1]])
    print("DevProbe  camera access", {"+-": "granted", "-+": "not requested", "--": "unavailable"}
          .get(profile[2:], "unknown"))
    for title, code in zip(("first view", "StoreKit 2 storefront", "atomic file and SQLite", "Core Data",
                            "local Keychain", "wide camera", "ultrawide camera", "front camera",
                            "Metal device", "Metal clear and readback", "Metal compile and draw"), flags):
        print(f"DevProbe  {title}  {STATUS[code]}")
    return active and flags[5:] == "++++++"


def probe_button(frame, taps):
    """Verify the test-only background at the edges and around the label."""
    if not frame or taps not in (0, 1):
        return False
    width, height, _, pixels = frame
    if width < 320 or height < 600 or len(pixels) != width * height * 4:
        return False
    expected = ((46, 31, 143), (20, 112, 84))[taps]
    for y in (.14, .35, .5, .65, .86):
        for x in ((.1, .9) if y == .5 else (.1, .5, .9)):
            i = (int(height * y) * width + int(width * x)) * 4
            if any(abs(a - b) > 30 for a, b in zip(pixels[i:i+3], expected)):
                return False
    return True


def probe_ready(kernel, frames, mobile, number, taps):
    """Never retry a tap. A stale JSON receipt alone does not authorize input."""
    if (frames.closed or not probe_button(frames.last, taps)
            or not foreground(kernel, b"L") or "Runner" not in processes(kernel)):
        return False
    record = probe_record(mobile, number)
    return record.get("taps") == taps and record.get("interactive") is True


def sideload(proc, kernel, sock, frames, job, audio, number=1):
    var = kernel.parent / "root/private/var"
    if number != 2:
        app = install_probe(proc, kernel, job, "LaunchProbe", b"dev.idroid.tests.launch")
        framework = app / "Frameworks/Current.dylib"
        print(f"LaunchProbe  executable={(app / 'Runner').is_file()}  "
              f"framework={framework.is_file()}  relative link={framework.is_symlink()}")
        if not (app / "Runner").is_file() or not framework.is_symlink() or not framework.is_file():
            raise RuntimeError("missing embedded library after installation")
    else:
        print("LaunchProbe  relaunch without installing again")
    home_button(proc, kernel, sock)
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
        if probe_record(mobile, number):
            seen.add("view")
        return len(seen) == 3 and frames.count > before
    displayed = wait_for(proc, 45, shown)
    status = var / "idroid/session-launch"
    response = status.read_bytes() if status.is_file() and status.stat().st_size == 2 else b"??"
    print(f"LaunchProbe  consumed={not request.exists()}  registered={response[:1] == b'+'}  "
          f"launch accepted={response[1:] == b'+'}  frames={frames.count - before}", *sorted(seen))
    print("LaunchProbe  visible markers", *(panel_flags(b"L", frames.last) or ("none-recognized",)))
    if not displayed or request.exists() or response != b"++":
        raise RuntimeError("LaunchProbe did not display its first view")
    for late in (False, True):
        if late and not wait_for(proc, 45, lambda: probe_record(mobile, number).get("seconds", 0) >= 30):
            raise RuntimeError("LaunchProbe lifecycle timer stalled")
        taps = int(late)
        if not wait_for(proc, 18, lambda: probe_ready(kernel, frames, mobile, number, taps)):
            raise RuntimeError("LaunchProbe button did not appear in the expected phase")
        # SpringBoard can still be animating an already active scene.
        time.sleep(1 if late else 2)
        if not probe_ready(kernel, frames, mobile, number, taps):
            raise RuntimeError("LaunchProbe button no longer in front")
        panel.touch(sock, 0, 0.5, 0.5)
        time.sleep(0.16)
        panel.touch(sock, 2, 0.5, 0.5)
        if not wait_for(proc, 8, lambda: probe_record(mobile, number).get("taps", 0) >= (2 if late else 1)):
            print("LaunchProbe  missed", "late" if late else "first", "tap, button still active",
                  probe_ready(kernel, frames, mobile, number, taps))
            raise RuntimeError("LaunchProbe did not receive a tap")
        if audio is None:
            continue
        if not late:
            try:
                status = speaker(audio)
            except (OSError, EOFError):
                status = "speaker unavailable"
            print("LaunchProbe  speaker", status)
        else:
            print("LaunchProbe  audio file and engine stage", audio_stage(mobile, number=number))
            print("LaunchProbe  app mixer stereo", audio_stage(mobile, mixer=True, number=number))
            print("LaunchProbe  selected output", audio_route(mobile, number))
            print("LaunchProbe  I/O preference", audio_buffer_request(mobile, number))
            print("LaunchProbe  audio session", audio_timing(mobile, number))
            print("LaunchProbe  audio mode and output",
                  audio_status(mobile, "AudioMode.txt", (b"default", b"measurement", b"other"), number),
                  audio_status(mobile, "AudioRequest.txt",
                               (b"automatic", b"unsupported", b"accepted", b"rejected"), number),
                  audio_status(mobile, "AudioChannels.txt", (b"mono", b"stereo", b"multi", b"none"), number))
    if probe_record(mobile, number).get("lateTap") is not True:
        raise RuntimeError("LaunchProbe did not confirm its late tap")
    print("LaunchProbe  displayed, recorded two taps, persisted data and stayed responsive after 30 seconds")
    print(f"Settings retained after sideload  {'Preferences' in processes(kernel)}")
    if number == 1:
        observe_product(proc, kernel, frames, mobile)
    elif number == 3:
        # Use the exact same acceptance check as a manually collected trial.
        record = iphone_trials.result_file(mobile, "LaunchTrials.json")
        if record is None or subprocess.run([sys.executable, "scripts/ipa-smoke.py", "--check", str(record)],
                                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            raise RuntimeError("LaunchProbe lifecycle record incomplete")
        print("LaunchProbe  build 1, relaunch and build 2 update verified in one data container")


def group_trial(proc, kernel, sock, frames, number, isolated=False):
    home = kernel.parent
    var = home / "root/private/var"
    state = var / "idroid"
    name = "IsolationProbe" if isolated else "GroupProbe"
    command, target = ("isolation", b"N") if isolated else ("group", b"B")
    if number != 2:
        version = iphone_trials.BUILDS[number - 1]
        job = stage_probe(home, f"{name}-{version}.ipa")
        app = install_probe(proc, kernel, job, name, b"dev.idroid.tests." + name.lower().encode("ascii"))
        if not isolated and not (app / "PlugIns/Reader.appex/Reader").is_file():
            print("GroupProbe  extension absent in installed app")
            return False
    home_button(proc, kernel, sock)
    before = frames.count
    status = state / ("session-" + command + "-launch")
    (state / ("session-" + command)).touch(exist_ok=False)
    def result():
        return iphone_trials.group_status(var / "mobile", number, isolated)
    shown = wait_for(proc, 35, lambda: foreground(kernel, target) and frames.count > before and result() is not None)
    value = result()
    registered = developer_states(status, 2) == "++"
    print(name, " trial", number, "registered", registered, "in foreground", shown, value or "no fresh marker")
    if shown:
        # Allow the app to finish the first layout and flush NSUserDefaults.
        time.sleep(3)
    expected = "isolated" if isolated else "created" if number == 1 else "persisted"
    return shown and registered and value == expected and not frames.closed and foreground(kernel, target)


def lifecycle_checks(proc, kernel, sock, frames, number, audio=None):
    """Record independent failures without losing subsequent Apple app results."""
    missing = []
    def check(label, operation):
        try:
            if operation() is not False:
                return
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            print(label, " trial failed", number, type(error).__name__)
        missing.append(label + " run " + str(number))
    if number > 1:
        def present():
            job = stage_probe(kernel.parent, "LaunchProbe-2.ipa") if number == 3 else None
            sideload(proc, kernel, sock, frames, job, audio, number)
        check("LaunchProbe", present)
    check("GroupProbe", lambda: group_trial(proc, kernel, sock, frames, number))
    if number == 1:
        check("IsolationProbe", lambda: group_trial(proc, kernel, sock, frames, number, isolated=True))
    return missing


def request_service_report(proc, home):
    check = home / "network-check.report"
    fd = os.open(check, os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_RDONLY, 0o600)
    try:
        command(home, b"Z")
        wait_for(proc, 30, lambda: os.fstat(fd).st_size >= 29)
        data = os.read(fd, 30)
    finally:
        os.close(fd)
        check.unlink()
    return data


def personalization_choice(flags, boxes, frame, mode, reference=None):
    """Only an explicit Turn Off label on the disposable first-run store sheet."""
    width, height, _, rgba = frame
    words = intro_words(boxes)
    subjects = ("personalized ads", "personalised ads", "personalized recommendations")
    known = [s for s in subjects if " " + s + " " in words]
    print("Store check  privacy page", *(s.replace(" ", "-") for s in (*subjects,
          "turn off", "turn on", "not now", "later", "continue", "allow notifications", "allow tracking",
          "don t allow", "ask app not to track", "disable", "enable", "no thanks", "skip")
          if " " + s + " " in words))
    if (set(flags) != {"privacy-prompt", "store-text"} or len(known) != 1 or
            any(" " + s + " " in words for s in (
                "agree", "accept", "terms", "sign in", "password", "verify", "install", "authorize",
                "payment", "pay", "buy", "subscribe", "confirm", "cancel", "allow tracking",
                "allow notifications", "don t allow", "face id", "touch id", "error", "submit"))
            or width < 320 or height < 600 or len(rgba) != 4 * width * height or len(rgba) > panel.MAX_FRAME_BYTES):
        return None
    label = tuple(("turn off " + known[0]).split())
    # Only the complete, isolated opt-out row is eligible. Text explaining
    # a settings switch in a paragraph is never a control.
    def find_row(items):
        rows = list(row_positions(items, width, height, label, .68, .96, minimum=85))
        if len(rows) != 1:
            return None
        x, y = rows[0]
        line = [b for b in items if abs((b[2] + b[4]/2) / height - y) < .018]
        if (not .445 < x < .555 or tuple(b[0] for b in line) != label or
                not all(.009 < b[4] / height < .042 for b in line) or
                not .28 < (line[-1][1] + line[-1][3] - line[0][1]) / width < .94):
            return None
        return x, y

    point = find_row(boxes)
    if not point:
        side, top = width // 16, int(height * .66)
        channel = 0 if mode == "11" else 1
        gray = b"".join(rgba[4 * (width * y + side) + channel:4 * (width * (y + 1) - side):4]
                        for y in range(top, int(height * .98)))
        _, parts = recognize(b"I", width - 2 * side, int(height * .98) - top, gray, mode)
        labels = [(s, x + side, y + top, w, h, c) for s, x, y, w, h, c in parts]
        text = intro_words(labels)
        print("Store check  privacy footer", *(s.replace(" ", "-") for s in (
              *subjects, "turn off", "turn on", "not now", "later", "no thanks", "continue", "disable", "enable")
              if " " + s + " " in text))
        point = find_row(labels)
    # The block pass can merge both choices or lose confidence on blue
    # lettering. Check a complete, independent line at the position found
    # on the first pass. Never infer an option from the other button.
    if not point and reference and reference[0] == known[0] and " turn off " in words:
        center = int(height * reference[1][1])
        margin = int(height * .026)
        top, bottom = center - margin, center + margin
        for channel in (0, 1):
            gray = rgba[4 * width * top + channel:4 * width * bottom:4]
            _, line = recognize(b"I", width, bottom - top, gray, "7")
            if tuple(b[0] for b in line) != label:
                print("Store check  opt-out line unmatched")
                continue
            point = find_row([(s, x, y + top, w, h, c) for s, x, y, w, h, c in line])
            print("Store check  opt-out line", "confirmed" if point else "position or confidence")
            if point:
                break
    print("Store check  opt-out", "identified" if point else "unconfirmed")
    return (known[0], point) if point else None


def store_first_run(frames, active, read, tap, checkpoint=lambda _: None):
    """Wait for the introductory animation. Decline personalization once on a fresh test root."""
    if not disposable_store():
        return False
    declined = retried = switched = searched = False
    intro_retry = False
    previous = None
    stalled = None
    for attempt in range(22):
        if attempt:
            time.sleep(3)
        if frames.closed or not frames.last or not active():
            return False
        frame = frames.last
        flags, boxes = read(b"I", frame, "11")
        print("Store check  first launch", *(flags or ("no-markers",)))
        if intro_flags(flags, True) and not (intro_retry or declined or retried or switched):
            # A cold first launch can ignore a tap during the animation.
            # Require at least 15 seconds of the same informational title
            # and button position, then reconfirm on the current frame.
            point, reason = store_intro_target(flags, boxes, *frame[:2])
            blocked = iphone_store.barrier((), boxes)
            if not point or blocked or iphone_store.has_price(boxes):
                note = reason if not point else blocked or "price"
                if note == "error":
                    words = intro_words(boxes)
                    for token in ("cannot connect", "unable to connect", "could not connect",
                                  "unable to", "cannot", "could not"):
                        if " " + token + " " in words:
                            note = "error marker " + token
                            break
                    # A fixed error can otherwise leave the caller waiting
                    # through 22 identical reads. This only stops input. The
                    # independent check in verify_store still has to pass.
                    if stalled is None or stalled[0] != frame:
                        stalled = frame, time.monotonic()
                    elif time.monotonic() - stalled[1] >= 15 and confirmed_intro_error(frames, active, read):
                        print("Store check  unchanged introduction error")
                        return False
                else:
                    stalled = None
                print("Store check  Continue retry withheld", note)
                previous = None
                continue
            title = frozenset(flags)
            if not previous or title != previous[0] or not iphone_store.matching_point(point, previous[1]):
                previous = (title, point, time.monotonic())
                continue
            if time.monotonic() - previous[2] < 15 or frames.last != frame:
                continue
            other, labels = read(b"I", frame, "6")
            second, reason = store_intro_target(other, labels, *frame[:2])
            blocked = iphone_store.barrier((), labels)
            if (frozenset(other) != title or blocked or iphone_store.has_price(labels) or not second or
                    not iphone_store.matching_point(point, second) or frames.closed or not active() or
                    frames.last != frame):
                print("Store check  Continue retry unconfirmed", blocked or reason)
                previous = None
                continue
            print("Store check  confirmed informational Continue after a stalled first launch")
            checkpoint("introduction retry")
            tap(point)
            intro_retry = True
            continue
        previous = None
        if "privacy-prompt" in flags:
            if declined or frames.last != frame:
                continue
            first = personalization_choice(flags, boxes, frame, "11")
            second = personalization_choice(*read(b"I", frame, "6"), frame, "6", first)
            if frame != frames.last:
                continue
            if (not first or not second or first[0] != second[0] or
                    not iphone_store.matching_point(first[1], second[1]) or frames.closed or not active()
                    or frame != frames.last):
                print("Store check  no input on unresolved privacy page")
                return False
            print("Store check  declining", first[0].replace(" ", "-"), "on disposable guest")
            checkpoint("personalization off")
            tap(first[1])
            declined = True
            continue
        if (not flags or intro_flags(flags, True) or intro_flags(flags, False)
                or store_launch_copy(flags, boxes, *frame[:2])
                or "loading" in flags and not iphone_store.barrier((f for f in flags if f != "loading"), boxes)):
            continue
        if (os.getenv("IDROID_STORE_SEARCH") == "1" and
                iphone_store.offline_search(flags, boxes, *frame[:2])):
            # Leave the result and any navigation to the independent checks below.
            return True
        if iphone_store.offline_catalog(flags, boxes):
            # A first load can fail before the system resolver and store
            # services are ready. Retry only the public catalog once.
            if frames.last != frame:
                continue
            other = read(b"I", frame, "red")
            if not iphone_store.offline_catalog(*other):
                print("Store check  connection page unconfirmed")
                return False
            pair = ((flags, boxes), other)
            if switched:
                if searched:
                    print("Store check  connection error persists after selecting Search")
                    return True
                print("Store check  another public category also reported a connection error")
                point = iphone_store.search_tab(*pair, *frame[:2])
                if not point:
                    return True
                if frames.closed or not active() or frames.last != frame:
                    continue
                print("Store check  opening Search without entering any text")
                checkpoint("search")
                tap(point)
                searched = True
                time.sleep(12)
                continue
            retry = None
            if not retried:
                points = [iphone_store.retry_point(*page, *frame[:2]) for page in pair]
                if iphone_store.matching_point(*points):
                    retry = points[0]
            tab = iphone_store.other_public_tab(*pair, *frame[:2])
            if frames.closed or not active() or frames.last != frame:
                continue
            if retry:
                print("Store check  retrying public catalog once")
                checkpoint("catalog retry")
                tap(retry)
                retried = True
            elif retried and tab:
                # Changing to another empty tab does not count as browsing.
                print("Store check  checking another public category after a connection error", tab[0])
                checkpoint("other category")
                tap(tab[1])
                switched = True
            else:
                print("Store check  no further confirmed catalog controls")
                return True  # still try the direct TestFlight link
            time.sleep(12)
            continue
        reason = iphone_store.barrier(flags, boxes)
        if reason:
            print("Store check  no further input", reason)
            return False
        return True
    return False


def check_today_after_search(frames, active, read, tap, checkpoint):
    """Try the public Today tab once after an empty TestFlight search, before any Get."""
    if (not disposable_store() or os.getenv("IDROID_STORE_SEARCH") != "1" or
            not frames.last or frames.closed or not active()):
        return False
    frame = frames.last
    a = read(b"I", frame, "11")
    if not iphone_store.offline_search(*a, *frame[:2]):
        return False
    b = read(b"I", frame, "red")
    point = iphone_store.today_from_search(a, b, *frame[:2])
    if not point or frames.closed or not active() or frames.last != frame:
        return False
    checkpoint("Today after search")
    if frames.closed or not active() or frames.last != frame:
        return False
    print("Store check  opening Today after the TestFlight search error")
    tap(point)
    time.sleep(12)
    return True


def confirmed_store_error(frames, active, read):
    """Only an unchanged connection-error page on a fresh store tab."""
    frame = frames.last
    if not frame or frames.closed or not active():
        return False
    for mode in ("11", "red"):
        if not iphone_store.offline_catalog(*read(b"I", frame, mode)):
            return False
    return not frames.closed and active() and frames.last == frame


def confirmed_intro_error(frames, active, read):
    """Leave a stalled What's New screen untouched. Never use this to authorize a tap."""
    frame = frames.last
    if not disposable_store() or not frame or frames.closed or not active():
        return False
    for mode in ("11", "6"):
        flags, boxes = read(b"I", frame, mode)
        if ("whats-new-text" not in flags or not intro_flags(flags, True)
                or store_intro_target(flags, boxes, *frame[:2]) != (None, "error")
                or iphone_store.barrier((), boxes) != "error" or iphone_store.has_price(boxes)
                or " could not " not in intro_words(boxes)):
            return False
        layout = store_error_layout(frame, boxes)
        if layout[:5] != ("high-confidence", "same-line", "body", "small", "could-not"):
            return False
    return active() and not frames.closed and frames.last == frame


def completed_storefront_query(var):
    docs = developer_documents(var)
    return docs is not None and "?" not in developer_states(docs / "DevProbe-storefront", 4)


def observe_store_sheet(frames, active, *, from_finder=False, native=False):
    label = "App Store handoff" if native else "StoreKit comparison"

    def inspect(action, frame, mode):
        flags, boxes = read_panel(action, frame, mode)
        if "welcome-text" in flags and active() and frames.last == frame:
            _, second = read_panel(action, frame, "red")
            shared = set(iphone_store.sheet_markers(boxes)).intersection(iphone_store.sheet_markers(second))
            if not frames.closed and active() and frames.last == frame:
                print(label, " welcome page", *(sorted(shared) or ["unconfirmed"]))
        return flags, boxes

    def product(*readings):
        if from_finder:
            # App Finder's own Preview label is not product content.
            for _, boxes, _, _ in readings:
                words = {b[0] for b in boxes}
                if words & {"storekit", "finder", "requires"} or not words & {"ratings", "reviews", "developer"}:
                    return False
        return all({"testflight-title", "product-details"} <= set(flags) and
                   not {"garageband-title", "catalog-text"} & set(flags) and
                   any(b[0] == "apple" and b[5] >= 85 for b in boxes)
                   for flags, boxes, _, _ in readings)

    # No input on this sheet, even if both reads see a Get button.
    result = iphone_store.read_twice(frames, active, inspect, b"T", product, 10)
    if not result:
        print(label, " TestFlight details unconfirmed")
        return False
    _, screens = result
    points = [iphone_store.get_point(*s) for s in screens]
    print(label, " TestFlight details visible, Get position",
          "confirmed" if iphone_store.matching_point(*points) else "unconfirmed")
    return True


def same_process_store_sheet(proc, kernel, frames, *, before_store=False):
    """Observe the public controller in the app that completed the StoreKit 2 query."""
    def active():
        return not frames.closed and foreground(kernel, b"D") and "DevRunner" in processes(kernel)

    if (not disposable_store() or os.getenv("IDROID_STORE_SHEET") != "1"
            or (os.getenv("IDROID_STORE_AFTER_STOREKIT") == "1") != before_store or not active()):
        return
    if before_store and (os.getenv("IDROID_STORE_OVERLAY") == "1" or os.getenv("IDROID_STORE_TRANSFER") == "1"
                         or "AppStore" in processes(kernel)):
        return
    docs = developer_documents(kernel.parent / "root/private/var")
    if not docs:
        return
    states = developer_states(docs / "DevProbe-storefront", 4)
    if states[1] != "+" or states[3] != "+":
        return
    marker = docs / "DevProbe-show-testflight"
    outcome = docs / "DevProbe-sheet"
    if any(p.exists() or p.is_symlink() for p in (marker, outcome)):
        raise RuntimeError("The same-process StoreKit comparison requires a fresh fixture")
    print("StoreKit comparison  requesting TestFlight in the app with a storefront",
          "before App Store launch" if before_store else "after App Store launch")
    before = frames.count
    marker.touch(exist_ok=False)
    try:
        wait_for(proc, 45, lambda: not active() or developer_states(outcome, 3) != "???")
        state = developer_states(outcome, 3)
        for name, value in zip(("storefront retained", "TestFlight loaded", "TestFlight presented"), state):
            print("DevProbe  StoreKit", name, STATUS[value])
        if (state == "+++" and not marker.exists() and active()
                and wait_for(proc, 8, lambda: not active() or frames.count > before) and active()):
            observe_store_sheet(frames, active)
    finally:
        marker.unlink(missing_ok=True)


def store_recommendation(proc, kernel, frames):
    """Observe the public TestFlight recommendation. Do not tap or count it as store browsing."""
    if (not disposable_store() or os.getenv("IDROID_STORE_OVERLAY") != "1"
            or os.getenv("IDROID_STORE_AFTER_STOREKIT") != "1"):
        raise RuntimeError("The recommendation check requires a disposable StoreKit first launch")

    def active():
        return not frames.closed and foreground(kernel, b"D") and "DevRunner" in processes(kernel)

    docs = developer_documents(kernel.parent / "root/private/var")
    sample = developer_states(docs / "DevProbe-storefront", 4) if docs else "????"
    if sample[1] != "+" or sample[3] != "+" or not active():
        print("StoreKit recommendation  no active app with a confirmed storefront")
        return
    marker = docs / "DevProbe-show-overlay"
    outcome = docs / "DevProbe-overlay"
    if any(p.exists() or p.is_symlink() for p in (marker, outcome, docs / "DevProbe-show-testflight")):
        raise RuntimeError("The recommendation check requires a fresh fixture")
    labels = ("requested", "presented", "store-error", "url-error", "timeout", "invalid-config",
              "background-scene", "cancelled", "product-unavailable", "unknown",
              "unsupported-platform", "client-invalid", "cloud-network", "privacy-acknowledgement",
              "unauthorized-data", "payment-not-allowed")
    print("StoreKit recommendation  requesting TestFlight")
    before = frames.count
    marker.touch(exist_ok=False)
    try:
        wait_for(proc, 45, lambda: not active() or "?" not in developer_states(outcome, len(labels)))
        state = developer_states(outcome, len(labels))
        print("StoreKit recommendation  callback",
              *(["unconfirmed"] if "?" in state else [k for k, v in zip(labels, state) if v == "+"] or ["skipped"]))
        if (state != "++" + "-" * (len(labels) - 2) or marker.exists() or not active()
                or not wait_for(proc, 8, lambda: not active() or frames.count > before) or not active()):
            return

        def visible(a, b):
            return iphone_store.testflight_recommendation(*a) and iphone_store.testflight_recommendation(*b)

        card = iphone_store.read_twice(frames, active, read_panel, b"T", visible, 5)
        print("StoreKit recommendation  TestFlight and Get visible", "verified" if card else "unconfirmed")
    finally:
        marker.unlink(missing_ok=True)


TRANSFER_FIELDS = ("progress", "HTTP 200", "temporary file", "TestFlight record", "completed",
                   "too large", "timeout", "cancelled", "offline", "DNS", "connection", "TLS",
                   "background interrupted", "session setup", "file error")


def transfer_summary(flags):
    if len(flags) != len(TRANSFER_FIELDS) or not set(flags) <= {"+", "-"}:
        return "unconfirmed"
    if flags[1:5] == "++++" and "+" not in flags[5:]:
        return "verified file"
    stages = [label for label, flag in zip(TRANSFER_FIELDS, flags) if flag == "+"]
    return "incomplete " + (", ".join(stages) or "no recognized stage")


def store_transfers(proc, kernel, frames):
    """Compare file transfers in a test app. Neither is an App Store install."""
    if (not disposable_store() or os.getenv("IDROID_STORE_TRANSFER") != "1"
            or os.getenv("IDROID_STORE_AFTER_STOREKIT") != "1" or os.getenv("IDROID_STORE_OVERLAY") == "1"):
        raise RuntimeError("The file transfer comparison needs its own disposable StoreKit launch")

    def active():
        return not frames.closed and foreground(kernel, b"D") and "DevRunner" in processes(kernel)

    docs = developer_documents(kernel.parent / "root/private/var")
    if not docs or not active():
        raise RuntimeError("The file transfer comparison needs the foreground developer app")
    marker = docs / "DevProbe-transfer-request"
    reports = {mode: docs / ("DevProbe-transfer-" + mode) for mode in ("foreground", "background")}
    if any(p.exists() or p.is_symlink() for p in (marker, *reports.values())):
        raise RuntimeError("The file transfer comparison needs a fresh fixture")
    print("DevProbe  public Apple JSON file transfer comparison")
    count = len(TRANSFER_FIELDS)
    marker.touch(exist_ok=False)
    try:
        wait_for(proc, 45, lambda: not active() or all(
            "?" not in developer_states(path, count) for path in reports.values()))
        consumed = not marker.exists() and not marker.is_symlink() and active()
        for mode, path in reports.items():
            state = developer_states(path, count) if consumed else ""
            print("DevProbe  public JSON", mode, transfer_summary(state))
    finally:
        marker.unlink(missing_ok=True)


def settings_before_store(proc, kernel, sock, frames):
    """Visit manual sign-in on a clean phone. Stop before entering any data."""
    if (not disposable_store() or os.getenv("IDROID_STORE_PRODUCT") != "1" or
            os.getenv("IDROID_STORE_SETTINGS") != "1" or frames.closed or not foreground(kernel, b"-") or
            {"Preferences", "AppStore"}.intersection(processes(kernel))):
        raise RuntimeError("Expected a fresh Settings and App Store comparison from Home")
    if not launch(proc, kernel, sock, frames, "Preferences", b"P"):
        raise RuntimeError("Settings did not stay in front before opening the App Store")
    frame = frames.last
    if (not frame or frames.closed or any(registration_page(*read_panel(b"P", frame, mode)) != "identifier-form"
                                         for mode in ("11", "6")) or frames.closed or frames.last != frame or
            not foreground(kernel, b"P")):
        raise RuntimeError("Settings Apple Account identifier form unconfirmed")
    print("Store check  leaving the Settings Apple Account identifier form empty")
    home_button(proc, kernel, sock, 20)
    if frames.closed or not foreground(kernel, b"-") or "AppStore" in processes(kernel):
        raise RuntimeError("Expected Home with the App Store unopened after Settings")


def storekit_first(proc, kernel, sock, frames):
    """Compare a fresh launch after the public storefront queries in DevProbe."""
    if not disposable_store() or os.getenv("IDROID_STORE_AFTER_STOREKIT") != "1":
        raise RuntimeError("StoreKit first launch requires a disposable store compositor session")
    var = kernel.parent / "root/private/var"
    folders = var / "mobile/Containers/Data/Application"
    if (any(folders.glob("*/Documents/DevProbe-view")) or any(folders.glob("*/Documents/DevProbe-storefront")) or
            "AppStore" in processes(kernel)):
        raise RuntimeError("StoreKit comparison requires fresh apps")
    print("StoreKit comparison  checking storefront availability before the first store launch")
    developer_session(proc, kernel, sock, frames, stage_probe(kernel.parent, "DevProbe.ipa"))
    if not completed_storefront_query(var) or frames.closed or not foreground(kernel, b"D"):
        raise RuntimeError("StoreKit comparison could not confirm the initial storefront queries")
    if os.getenv("IDROID_STORE_TRANSFER") == "1":
        store_transfers(proc, kernel, frames)
    if os.getenv("IDROID_STORE_OVERLAY") == "1":
        store_recommendation(proc, kernel, frames)
        home_button(proc, kernel, sock, 20)
    elif os.getenv("IDROID_STORE_SHEET") == "1" and os.getenv("IDROID_STORE_TRANSFER") != "1":
        # Observe the same public controller on a fresh root before a
        # native launch can change first-run state. No input on the sheet.
        same_process_store_sheet(proc, kernel, frames, before_store=True)
        home_button(proc, kernel, sock, 20)
    else:
        home_button(proc, kernel, sock)
    if frames.closed or not foreground(kernel, b"-") or "AppStore" in processes(kernel):
        raise RuntimeError("StoreKit comparison lost Home before the first store launch")


def store_sheet(proc, kernel, sock, frames, audio):
    """Observe the product controller in our own fixture after a native store error."""
    if not audio or not disposable_store() or os.getenv("IDROID_STORE_SHEET") != "1":
        raise RuntimeError("StoreKit comparison requires a disposable store compositor session")
    home = kernel.parent
    mobile = home / "root/private/var/mobile"
    folders = mobile / "Containers/Data/Application"
    first = os.getenv("IDROID_STORE_AFTER_STOREKIT") == "1"
    if any(folders.glob("*/Documents/LaunchTrials.json")) or (
            not first and any(folders.glob("*/Documents/DevProbe-view"))):
        raise RuntimeError("StoreKit comparison requires a fresh test app")
    if first:
        if not completed_storefront_query(mobile.parent):
            raise RuntimeError("The earlier StoreKit query could not be verified")
    else:
        print("StoreKit comparison  checking storefront availability after the native store error")
        developer_session(proc, kernel, sock, frames, stage_probe(home, "DevProbe.ipa"))
        same_process_store_sheet(proc, kernel, frames)
    print("StoreKit comparison  observing the public TestFlight product sheet")
    sideload(proc, kernel, sock, frames, stage_probe(home), audio)
    if not store_observation(mobile)[3]:
        print("StoreKit comparison  no product controller presentation")
        return

    def active():
        return foreground(kernel, b"L") and "Runner" in processes(kernel)

    observe_store_sheet(frames, active)


def testflight_https(proc, kernel, sock, frames, active):
    """Try Apple's canonical US link from Home after a failed region-neutral store link."""
    if not disposable_store():
        return False
    trigger = kernel.parent / "root/private/var/idroid/session-https-testflight"
    if trigger.exists() or frames.closed or not active():
        return False
    home_button(proc, kernel, sock)
    if frames.closed or not foreground(kernel, b"-") or active():
        print("Store check  Home transition unconfirmed")
        return False
    before = frames.count
    trigger.touch(exist_ok=False)
    if not wait_for(proc, 45, lambda: not trigger.exists() and frames.count > before and
                    (active() or foreground(kernel, b"U"))):
        print("Store check  TestFlight HTTPS link had no confirmed transition")
        return False
    time.sleep(5)
    if frames.closed or not active():
        print("Store check  TestFlight HTTPS link outside App Store")
        return False
    print("Store check  TestFlight HTTPS link opened App Store")
    return True


def verify_store(proc, kernel, sock, frames, outcome, audio=None, checkpoint=lambda _: None):
    """Manual check, only on the workflow's disposable signed-out guest."""
    home = kernel.parent
    state = home / "root/private/var/idroid"
    request = state / "session-check-testflight"
    installed = state / "session-testflight-registered"
    if (os.environ.get("GITHUB_EVENT_NAME") != "workflow_dispatch" or
            os.environ.get("IDROID_VERIFY_STORE") != "1" or os.environ.get("IDROID_TARGET") != "local" or
            request.exists() or installed.exists()):
        raise RuntimeError("Free TestFlight check requires a fresh manual session")

    def active():
        return foreground(kernel, b"I") and "AppStore" in processes(kernel)

    def tap(point):
        panel.touch(sock, 0, *point)
        time.sleep(.08)
        panel.touch(sock, 2, *point)

    print("Store check  checking for two loaded App Store categories")
    compositor = os.getenv("IDROID_STORE_COMPOSITOR") == "1"
    tries = 9 if compositor else 1
    ready = not compositor or store_first_run(frames, active, read_panel, tap, checkpoint)
    if compositor and os.getenv("IDROID_STORE_SEARCH") == "1":
        def search_result(a, b):
            return iphone_store.native_testflight_result(*a) and iphone_store.native_testflight_result(*b)

        results = ready and iphone_store.read_twice(frames, active, read_panel, b"I", search_result, 5)
        print("Store search  native TestFlight result", "verified" if results else "unverified")
        if ready and not results:
            check_today_after_search(frames, active, read_panel, tap, checkpoint)
    browsed = ready and iphone_store.browse(frames, active, read_panel, tap, tries=tries)
    sent = registered = launched = False
    if outcome[1:3] != "+-" or outcome[7] != "+":
        print("Store check  expected App Store without TestFlight and a valid public listing")
    elif ready:
        # A product can still open directly if the category navigation did
        # not load. Require an actual product page before deciding to tap.
        if not browsed and active() and (confirmed_feature_list(kernel, frames) or
                                         compositor and confirmed_store_error(frames, active, read_panel)):
            # A URL sent to the already-frontmost store can leave the
            # framebuffer unchanged. Open the link from SpringBoard so
            # the foreground and frame checks describe a fresh transition.
            print("Store check  returning Home before the product link")
            home_button(proc, kernel, sock)
        checkpoint("TestFlight link")
        opened = launch(proc, kernel, sock, frames, "AppStore", b"T")
        if opened and compositor and not browsed and confirmed_store_error(frames, active, read_panel):
            # This is still before any Get attempt. A browser transition
            # does not authorize input. Both paths share one final guard.
            checkpoint("TestFlight HTTPS link")
            opened = testflight_https(proc, kernel, sock, frames, active)
        if opened:
            sent = iphone_store.request_get(frames, active, read_panel, tap, tries=tries)
    if sent:
        request.touch(exist_ok=False)
        try:
            for _ in range(10):
                if wait_for(proc, 6, lambda: developer_states(installed, 1) == "+"):
                    registered = True
                    break
                flags, boxes = read_panel(b"T", frames.last)
                reason = iphone_store.barrier(flags, boxes)
                if reason or frames.closed or not active():
                    print("Store check  no further input", reason or "store no longer active")
                    break
        finally:
            request.unlink(missing_ok=True)
    if registered:
        before = frames.count
        command(home, b"T")
        launched = wait_for(proc, 45, lambda: foreground(kernel, b"T") and frames.count > before)
        if launched:
            time.sleep(5)
            launched = not frames.closed and foreground(kernel, b"T")
    if not sent and active() and not frames.closed:
        frame = frames.last
        flags, _ = read_panel(b"I", frame)
        if "store-intro" in flags:
            for markers in feature_footer(frame):
                print("Store check  feature sheet footer", *markers)
    results = {"category browsing": browsed, "TestFlight Get": sent,
               "TestFlight registration": registered, "TestFlight launch": launched}
    for label, ok in results.items():
        print("Store result ", label, "verified" if ok else "unverified")
    if (compositor and not ready and not sent and not browsed and os.getenv("IDROID_STORE_SHEET") == "1"
            and confirmed_intro_error(frames, active, read_panel)):
        # No tap on the App Store sheet. Leave via the Home key and
        # require SpringBoard before starting the separate test apps.
        print("StoreKit comparison  leaving the stalled introduction untouched")
        checkpoint("StoreKit after introduction error")
        before = frames.count
        home_button(proc, kernel, sock, 20)
        if not frames.closed and foreground(kernel, b"-") and not active():
            store_sheet(proc, kernel, sock, frames, audio)
        else:
            print("StoreKit comparison  Home unconfirmed",
                  "closed" if frames.closed else "asleep" if frames.on is False else "connected",
                  "new frame" if frames.count > before else "no new frame",
                  "App Store in front" if active() else "foreground unknown")
    elif (compositor and ready and not sent and not browsed and
            confirmed_store_error(frames, active, read_panel)):
        if os.getenv("IDROID_STORE_SHEET") == "1":
            checkpoint("StoreKit comparison")
            store_sheet(proc, kernel, sock, frames, audio)
        else:
            # Distinguish a failed public feed from the account view after
            # first-run setup. The account page is observed without any input.
            print("Store check  opening the account shortcut from an empty catalog")
            checkpoint("account shortcut")
            home_button(proc, kernel, sock)
            launch(proc, kernel, sock, frames, "AppStore", b"M")
    return [label for label, ok in results.items() if not ok]


def wide_intro_check(missing, kernel, frames):
    """Try a different supported display only while still behind a feature list."""
    return ("category browsing" in missing and "TestFlight Get" in missing
            and confirmed_feature_list(kernel, frames))


def confirmed_feature_list(kernel, frames):
    if frames.closed or not frames.last or not foreground(kernel, b"I"):
        return False
    frame = frames.last
    for mode in ("11", "6"):
        flags, boxes = read_panel(b"I", frame, mode)
        # No payment, account, privacy decision, error, or ambiguous button.
        eligible = store_intro_scroll(tuple(f for f in flags if f != "store-tabs"), boxes, frame)
        print("Store check  informational list only", eligible)
        if not eligible:
            return False
    return not frames.closed and frames.last == frame and foreground(kernel, b"I")


def web_catalog(proc, kernel, sock, frames):
    """Observe public links on an opted-in signed-out test root. No page input."""
    if (os.getenv("IDROID_WEB_CATALOG") != "1" or os.getenv("IDROID_VERIFY_STORE") == "1"
            or os.getenv("IDROID_STORE_COMPOSITOR") == "1"):
        raise RuntimeError("Web catalog comparison requires its own iPhone session")
    state = kernel.parent / "root/private/var/idroid"
    for name in ("testflight", "garageband"):
        home_button(proc, kernel, sock)
        before = frames.count
        trigger = state / ("session-web-" + name)
        trigger.touch(exist_ok=False)

        def opened():
            return (not trigger.exists() and frames.count > before
                    and (foreground(kernel, b"U") or foreground(kernel, b"I")))

        if not wait_for(proc, 45, opened):
            print("Web catalog ", name, "no transition")
            continue
        result = "unconfirmed"
        for _ in range(8):
            time.sleep(4)
            if frames.closed or not frames.last:
                break
            if foreground(kernel, b"I"):
                result = "opened App Store"
                break
            if not foreground(kernel, b"U"):
                result = "left Safari"
                break
            frame = frames.last
            readings = [read_panel(b"T", frame, mode) for mode in ("11", "6")]
            if any(iphone_store.barrier(*page) for page in readings):
                result = "prompt or error"
                break
            if (all(iphone_store.web_product(name, *page) for page in readings)
                    and not frames.closed and frames.last == frame and foreground(kernel, b"U")):
                result = "Safari listing verified"
                break
        print("Web catalog ", name, result)


def store_display():
    if os.getenv("IDROID_STORE_IPHONE14") == "1":
        return "1170x2532@3"
    # Same usable width and aspect ratio in points as PhoneDisplay.
    return "1080x2316@3" if os.getenv("IDROID_STORE_FHD") == "1" else "720x1544@2"


def finder_session(proc, kernel, sock, frames, job):
    """Use the same uninstrumented App Finder IPA as the APK build."""
    if (os.getenv("IDROID_APP_FINDER") != "1" or os.getenv("IDROID_SESSION_GPU") != "1" or
            os.getenv("IDROID_VERIFY_STORE") == "1" or os.getenv("GITHUB_EVENT_NAME") != "workflow_dispatch" or
            os.getenv("IDROID_TARGET") != "local" or os.getenv("RUNNER_ARCH") != "ARM64" or
            os.getenv("RUNNER_OS") != "Linux" or not job):
        raise RuntimeError("App Finder requires the separate disposable iPhone check")

    def active():
        return not frames.closed and foreground(kernel, b"A") and "AppFinder" in processes(kernel)

    def tap(point):
        panel.touch(sock, 0, *point)
        time.sleep(.16)
        panel.touch(sock, 2, *point)

    state = kernel.parent / "root/private/var/idroid"
    marker = state / "session-finder"
    result = state / "session-finder-launch"
    if any(p.exists() or p.is_symlink() for p in (marker, result)) or "AppFinder" in processes(kernel):
        raise RuntimeError("App Finder requires a fresh launch")
    install_probe(proc, kernel, job, "AppFinder", b"dev.shahrdazri.s23lab.appfinder")
    before = frames.count
    marker.touch(exist_ok=False)
    if not wait_for(proc, 45, lambda: not marker.exists() and developer_states(result, 2) == "++"
                    and active() and frames.count > before):
        raise RuntimeError("App Finder did not reach the foreground")
    print("App Finder  installed and launched in iOS")
    sheet = os.getenv("IDROID_APP_FINDER_SHEET") == "1"
    native = os.getenv("IDROID_APP_FINDER_NATIVE") == "1"
    if sheet or native:
        if (sheet and native) or os.getenv("IDROID_APP_FINDER_WEB") == "1" or not iphone_store.free_listing():
            print("App Finder  need a separate run and a verified free TestFlight product")
            return False
        if not iphone_finder.browse(frames, active, read_panel, tap, recognize):
            return False
        before = frames.count
        control = "open-store" if native else "preview"
        if not iphone_finder.check_page(frames, active, read_panel, tap, control, set()):
            print("App Finder ", control, "control unconfirmed")
            return False
        if native:
            def in_store():
                return not frames.closed and foreground(kernel, b"I") and "AppStore" in processes(kernel)

            if not wait_for(proc, 45, lambda: frames.count > before and in_store()):
                print("App Finder  native store foreground unconfirmed")
                return False
            print("App Finder  App Store reached the foreground, observation only")
            return observe_store_sheet(frames, in_store, from_finder=True, native=True)
        print("App Finder  requested the TestFlight sheet, observation only")
        if not wait_for(proc, 15, lambda: frames.count > before and active()):
            return False
        return observe_store_sheet(frames, active, from_finder=True)
    if os.getenv("IDROID_APP_FINDER_WEB") == "1":
        return iphone_finder.browse_web(frames, active, read_panel, tap, recognize)
    return iphone_finder.browse(frames, active, read_panel, tap, recognize)


class RestartBeforeHome(RuntimeError):
    """launchd ended its first boot with reboot() before any UI input."""


def initial_panel(proc, sock, address, ready):
    if not wait_for(proc, 30, address.is_socket):
        raise RuntimeError("no private panel socket")
    sock.connect(str(address))
    frames = panel.Frames(sock)
    frames.start()
    if not wait_for(proc, 300, lambda: ready.is_file() and frames.count > 0):
        print(f"Home notification={ready.is_file()}  frames={frames.count}  link closed={frames.closed}")
        raise RuntimeError("no interactive Home Screen")
    return frames


def inspect(proc, kernel, sock, address, job, developer, camera=None, phase="standard", checkpoint=lambda _: None):
    home = kernel.parent
    ready = home / "root/private/var/idroid/home-ready"
    try:
        frames = initial_panel(proc, sock, address, ready)
    except (RuntimeError, OSError) as error:
        # kernel/bsd_misc.cpp and Kernel.takeEnd use 'R' for restart and
        # 'H' for power off. Never replay a session after this point.
        if proc.poll() == ord("R"):
            raise RestartBeforeHome("iOS requested a restart before Home") from error
        raise
    print(f"Home Screen ready  frames={frames.count}")
    if frames.on is False:
        for down in (1, 0):
            sock.sendall(struct.pack("<5I", panel.KEY, 0x0C, 0x30, down, 0))
            time.sleep(0.1)
        if not wait_for(proc, 10, lambda: frames.on):
            raise RuntimeError("display asleep")
    lifecycle = os.getenv("IDROID_IPA_LIFECYCLE") == "1"
    if phase == "finder":
        wait_for(proc, 25, lambda: (ready.parent / "session-content").is_file())
        store_transport(home)
        return ([] if finder_session(proc, kernel, sock, frames, job) else ["App Finder browsing"]), False
    if phase == "store-prep":
        # Let the system finish the initial app migration and check
        # connectivity before any request to open the store or its links.
        print("Store check  first boot, no store launch or sideload")
        service_registration(home)
        network_evidence(report(request_service_report(proc, home)))
        system_resolver(home)
        store_transport(home)
        return [], False
    if phase == "relaunch":
        failed = lifecycle_checks(proc, kernel, sock, frames, 2, address.with_name("audio"))
        # Match the first launch. Let UIKit background GroupProbe and
        # flush its preferences before stopping the entire guest.
        if foreground(kernel, b"B"):
            home_button(proc, kernel, sock)
            time.sleep(3)
        return failed, False
    if job is None:
        wide = phase == "wide"
        compositor = phase == "store-gpu"
        failed = []
        if compositor:
            # Give the same fresh iPhone time to register its first network
            # service before opening the App Store. Do not suppress a failed
            # store test when a transport check times out.
            print("Store check  waiting for the first network update")
            wait_for(proc, 25, lambda: (ready.parent / "session-content").is_file())
            store_transport(home)
            if os.getenv("IDROID_STORE_SETTINGS") == "1":
                checkpoint("Settings Apple Account")
                settings_before_store(proc, kernel, sock, frames)
            if os.getenv("IDROID_STORE_AFTER_STOREKIT") == "1":
                checkpoint("DevProbe storefront")
                storekit_first(proc, kernel, sock, frames)
            print("Requesting the App Store with display", store_display())
        elif wide:
            print("Requesting the App Store at 520 x 1116 points with 2x backing")
        else:
            reopen_developer(proc, kernel, frames)
            document_session(proc, kernel, frames, reboot=True)
            if lifecycle:
                failed = lifecycle_checks(proc, kernel, sock, frames, 3, address.with_name("audio"))
            print("Looking for the signed-out registration link in Settings after reboot")
            launch(proc, kernel, sock, frames, "Preferences", b"P", registration=True)
            print("Requesting the App Store again at the stock iPhone 14 size")
        checkpoint("store launch")
        if compositor and any(os.getenv(key) == "1" for key in STORE_LINKS):
            if not launch(proc, kernel, sock, frames, "AppStore", b"I", first_link=True):
                raise RuntimeError("The public link did not open a new native App Store view")
        else:
            launch(proc, kernel, sock, frames, "AppStore", b"I")
        service_registration(home)
        outcome = report(request_service_report(proc, home))
        network_evidence(outcome)
        system_resolver(home)
        if os.environ.get("IDROID_VERIFY_STORE") == "1":
            missing = verify_store(proc, kernel, sock, frames, outcome, address.with_name("audio"), checkpoint)
            return failed + missing, not (wide or compositor) and wide_intro_check(missing, kernel, frames)
        if os.getenv("IDROID_WEB_CATALOG") == "1":
            web_catalog(proc, kernel, sock, frames)
        return failed, False
    data = request_service_report(proc, home)
    account = launch(proc, kernel, sock, frames, "Preferences", b"P")
    store = launch(proc, kernel, sock, frames, "AppStore", b"I")
    outcome = report(data)
    service_registration(home)
    signup = signup_launch(proc, kernel, sock, frames)
    print("Requesting the App Store account page on a fresh iPhone")
    launch(proc, kernel, sock, frames, "AppStore", b"M")
    print("Requesting the Apple Account website in iOS")
    launch(proc, kernel, sock, frames, "MobileSafari", b"H")
    print("Requesting the TestFlight listing on a fresh iPhone")
    listing = launch(proc, kernel, sock, frames, "AppStore", b"T")
    print("Requesting the iCloud website in iOS")
    launch(proc, kernel, sock, frames, "MobileSafari", b"O")
    print("Requesting the GarageBand listing via the shared product link")
    launch(proc, kernel, sock, frames, "AppStore", b"G")
    reachable = network_evidence(outcome)
    system_resolver(home)
    store_transport(home)
    failed = []
    try:
        sideload(proc, kernel, sock, frames, job, address.with_name("audio"))
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        # Keep the failure but let DevProbe establish its reboot markers.
        print("LaunchProbe  first launch failed", type(error).__name__)
        failed.append("LaunchProbe run 1")
    camera_and_metal = developer_session(proc, kernel, sock, frames, developer)
    document_session(proc, kernel, frames)
    if lifecycle:
        failed.extend(lifecycle_checks(proc, kernel, sock, frames, 1))
    # A permission sheet may stay up if the renderer never clearly shows
    # both choices. Finish the unrelated probes before opening any camera.
    capture_ok = None
    if camera is not None and os.getenv("IDROID_CAMERA_PROBE") == "1":
        try:
            capture_ok = capture_probe(proc, kernel, frames, camera)
            home_button(proc, kernel, sock)
        except (OSError, subprocess.SubprocessError, RuntimeError) as problem:
            print("CameraProbe  setup failed", type(problem).__name__)
            capture_ok = False
        print("CameraProbe  end to end", "verified" if capture_ok else "unverified")
    if camera is not None:
        camera_session(proc, kernel, frames, camera)
    # TestFlight is a separate download and should be absent from a clean root.
    # A response from a public page is not an authorization check.
    problems = [label for label, ready in (
        ("Settings", account), ("App Store", store), ("Safari account creation launch", signup),
        ("TestFlight listing request", listing), ("sign-in helper and store registration", outcome[:2] == "++"))
                if not ready]
    if any(c not in "+R" for c in outcome[3:5]):
        problems.append("account or store HTTPS")
    if not reachable:
        problems.append("guest reachability or public TestFlight lookup")
    if camera is not None and not camera_and_metal:
        problems.append("camera inventory or Metal readback")
    if capture_ok is False:
        problems.append("CameraProbe video delivery")
    problems.extend(failed)
    # Once both probes have run, reboot tests are independent. Keep the
    # original failure visible, even if a fresh launch later works.
    if problems:
        print("First boot checks failed", *problems)
    return problems, False


def event_lines(events, start=0, stop=None):
    """Use complete kernel records and skip overlong lines in bounded chunks."""
    with events.open("rb") as stream:
        # A checkpoint may arrive in the middle of a record. Drop it on
        # both sides of the boundary, including its otherwise valid suffix.
        partial = False
        if start:
            stream.seek(start - 1)
            partial = stream.read(1) != b"\n"
        while stop is None or start < stop:
            line = stream.readline(1600 if stop is None else min(1600, stop - start))
            if not line:
                break
            start += len(line)
            if line.endswith(b"\n"):
                if not partial:
                    yield line
                partial = False
            else:
                partial = True


def camera_events(events):
    """Count only known lifecycle messages produced by our capture provider."""
    totals = Counter()
    for line in event_lines(events):
        if b"camera-provider " not in line:
            continue
        for marker in (b"create", b"pending video", b"pending still", b"open:", b"pool busy",
                       b"cannot fill output", b"first video", b"callbacks"):
            if b"camera-provider " + marker in line:
                totals[marker.decode("ascii").rstrip(":")] += 1
                break
    return sorted(totals.items())


def camera_error_signals(events):
    """Only classify fixed messages from the synthetic guest. Never print the trace."""
    signals = (b"AVFoundationErrorDomain", b"NSOSStatusErrorDomain", b"NSXPCConnection",
               b"NSCocoaErrorDomain", b"NSUnderlyingError", b"not authorized", b"invalid format",
               b"session interrupted", b"cannot start", b"cannot connect", b"unsupported format",
               b"not supported", b"not running", b"no such process", b"connection invalidated",
               b"insufficient resources", b"out of memory", b"failed to create", b"cannot create",
               b"permission denied", b"startRunning", b"FigCaptureSession", b"FigCaptureSource",
               b"FigCaptureDevice", b"FigCaptureStream", b"FigCapturePipeline", b"FigCaptureSink",
               b"FigCaptureGraph", b"FigCaptureServer", b"FigCaptureClient", b"FigCaptureConnection")
    names = {signal.lower(): signal.decode("ascii") for signal in signals}
    # Group startup failures by stage. A repeated unsupported read is
    # different from an unsuccessful capture graph or a disconnected peer.
    stages = (b"CopyProperty", b"SetProperty", b"Create", b"Invalidate", b"Start", b"Stop",
              b"Configure", b"Commit", b"SessionPreset", b"Format", b"Output", b"Buffer",
              b"Clock", b"Source", b"Sink", b"CaptureGraph", b"Connection", b"XPC", b"Client",
              b"Reserve", b"Assert", b"Permission", b"Thermal", b"Power", b"Busy", b"Timeout",
              b"MediaServices", b"VideoProcessor", b"Metal", b"IOSurface")
    startup = {stage.lower(): "-12787 mentions " + stage.decode("ascii") for stage in stages}
    totals = Counter()
    for line in event_lines(events):
        if b"write fd 1:" in line or b"writev fd 1:" in line or b" fd 1]" in line:
            continue
        if b"-12787" in line:
            totals["startup OSStatus -12787"] += 1
        if b" fd 2" in line or b"FigCapture" in line or b"Error" in line or b"-12787" in line:
            lower = line.lower()
            if b"-12787" in line:
                for keyword, name in startup.items():
                    if keyword in lower:
                        totals[name] += 1
            for keyword, name in names.items():
                if keyword in lower:
                    totals[name] += 1
    return sorted(totals.items())


CAPTURE_STAGES = ("loaded", "factory", "made-device", "configured", "requested",
                  "missing-outputs", "opening", "opened", "first-frame", "device-properties",
                  "clock", "stream-array", "read-stream", "stream-properties", "formats", "made-format",
                  "write-stream", "chose-format", "rejected-format", "invalidated-stream", "invalidated-device",
                  "unsupported-stream-property", "unsupported-device-property", "frame-rate", "lens-properties")


def camera_stages(result):
    values = developer_states(result, len(CAPTURE_STAGES))
    if "?" in values:
        return ["unavailable"]
    return [name for name, flag in zip(CAPTURE_STAGES, values) if flag == "+"] or ["no-marker"]


def store_error_signals(events, start=0, stop=None):
    """Fixed categories only. Never return a URL, identifier or guest log line."""
    totals = Counter()
    errors = {b"-999": "request cancelled", b"-1000": "invalid URL", b"-1001": "timeout",
              b"-1002": "unsupported URL", b"-1003": "host not found", b"-1004": "host unreachable",
              b"-1005": "connection lost", b"-1006": "DNS", b"-1009": "offline",
              b"-1011": "bad response", b"-1012": "authentication cancelled",
              b"-1013": "authentication required", b"-1022": "transport security",
              b"-1200": "secure connection", b"-1201": "certificate date",
              b"-1202": "untrusted certificate", b"-1203": "certificate root",
              b"-1206": "client certificate required"}
    url = re.compile(rb"\b(?:NSURLErrorDomain|kCFErrorDomainCFNetwork)\s+(?:Code=|error )(-[0-9]{3,4})\b")
    # Keep the domain and small NSError code only. A library error, a
    # cancelled XPC request and a network failure need different fixes.
    service = re.compile(rb"\b(AMSErrorDomain|ASDErrorDomain|SKErrorDomain|NSCocoaErrorDomain|"
                         rb"NSPOSIXErrorDomain|AKAuthenticationError) Code=(-?[0-9]{1,4})(?=[ \t\r\n,}]|$)")
    domains = (b"AMSErrorDomain", b"ASDErrorDomain", b"SKErrorDomain", b"NSURLErrorDomain",
               b"NSCocoaErrorDomain", b"AKAuthenticationError", b"NSPOSIXErrorDomain",
               b"NSXPCConnection", b"NSUnderlyingError")
    categories = (b"failed to load", b"not connected", b"no storefront", b"network unavailable",
                  b"cannot connect", b"bag load failed", b"invalid response", b"no such process",
                  b"connection invalidated", b"no active account", b"no account", b"not signed in",
                  b"account not found", b"unable to connect", b"not authorized", b"permission denied",
                  b"not permitted", b"no such device", b"operation not supported", b"timed out",
                  b"failed to fetch", b"service unavailable", b"could not be found")
    for line in event_lines(events, start, stop):
        # stderr can pass straight through to the file, or be mirrored
        # by the guest's trap log. Ignore the separate stdout mirror.
        if b"write fd 1:" in line or b"writev fd 1:" in line or b" fd 1]" in line:
            continue
        if b"write fd 2:" in line or b"writev fd 2:" in line or b" fd 2]" in line:
            totals["stderr records"] += 1
        if result := (iphone_services.socket_result(line) or iphone_services.abi_failure(line)
                      or iphone_services.profile_sample(line)):
            totals[result] += 1
            continue
        # Skip high-volume kernel syscall records without doing text searches.
        if line.startswith(b"[") and b"] " in line and b") = " in line and b"fd 2]" not in line:
            continue
        for code in url.findall(line):
            if code in errors:
                totals[errors[code]] += 1
        for domain, code in service.findall(line):
            totals[f"{domain.decode('ascii')} {int(code)}"] += 1
            if domain == b"AMSErrorDomain":
                totals.update(iphone_services.media_subjects(line, code))
        for label in domains:
            if label in line:
                totals[label.decode("ascii")] += 1
        lower = line.lower()
        for label in categories:
            if label in lower:
                totals[label.decode("ascii")] += 1
        # Localized reasons may occupy their own lines. Count the fixed
        # phrases only, not an arbitrary value from the NSError.
        for reason in set(iphone_services.MEDIA_REASON.findall(lower)):
            totals[reason.decode("ascii")] += 1
    return sorted(totals.items())


def store_trace(events, checkpoints):
    """Count each store interval once, including the signed-out boot baseline."""
    totals = Counter()
    start, label = 0, "before launch"
    for next_label, stop in [*checkpoints, (None, events.stat().st_size)]:
        counts = dict(store_error_signals(events, start, stop))
        totals.update(counts)
        counts.pop("stderr records", None)
        if counts:
            print("Store interval ", label, sorted(counts.items()))
        start, label = stop, next_label
    return sorted(totals.items())


def store_service_lookups(root, events=None):
    return iphone_services.failed_lookups(root, event_lines, events)


def store_dns(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as reader:
            if stat.S_ISREG(os.fstat(fd).st_mode):
                return iphone_services.dns_lookups(reader.read(12289))
    except OSError:
        pass
    return "unavailable"


def kernel_fault_locations(kernel, faults):
    """Symbolize only our own static ikernel. No addresses, binaries or source paths leave the runner."""
    if not faults:
        return
    sites = dict.fromkeys(site for _, trace in faults for site in trace if site > 0)
    if not sites:
        return
    try:
        result = subprocess.run(["addr2line", "-e", kernel, *map(hex, sites)],
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5, check=True)
    except (OSError, subprocess.SubprocessError):
        return
    lines = result.stdout.splitlines()
    if len(lines) != len(sites):
        return
    root = Path(__file__).resolve().parents[1] / "kernel"
    for site, line in zip(sites, lines):
        hit = re.fullmatch(rb"(?:.*/)?kernel/([a-zA-Z0-9_]+\.(?:cpp|h|S)):(\d{1,6})(?: \(discriminator \d+\))?", line)
        if hit and (root / hit[1].decode("ascii")).is_file():
            sites[site] = (hit[1] + b":" + hit[2]).decode("ascii")
    for service, trace in faults:
        for location in dict.fromkeys(sites.get(site) for site in trace):
            if location:
                yield service, "kernel fault via " + location


def service_exits(events, kernel=None):
    """Report counts by known service and reason, never guest messages or paths."""
    names = (b"com.apple.DocumentManager.Service", b"PhotosFileProvider", b"fileproviderd",
             b"bird", b"cloudd", b"filecoordinationd", b"accountsd", b"appleaccountd", b"akd",
             b"AuthenticationServicesAgent", b"AKAppSSOExtension", b"amsaccountsd", b"appstored",
             b"itunesstored", b"devicecheckd", b"AppStore", b"cameracaptured", b"Camera",
             b"fairplayd", b"fairplayd.H2", b"locationd", b"CommCenter", b"adprivacyd",
             b"networkserviceproxy", b"symptomsd",
             b"SpringBoard", b"backboardd", b"runningboardd", b"powerd", b"thermalmonitord",
             b"watchdogd", b"configd", b"usermanagerd", b"containermanagerd",
             b"MobileSafari", b"com.apple.WebKit.WebContent", b"com.apple.WebKit.Networking",
             b"com.apple.WebKit.GPU", b"SafariViewService")
    binary = b"(" + b"|".join(re.escape(name) for name in names) + b")"
    path = rb"/(?:System|usr|Applications|private/preboot/Cryptexes)/[^\r\n]*/" + binary
    base = rb"ikernel: (?:jetsam: )?pid [0-9]+ \(" + path
    pattern = re.compile(base + rb", host [0-9]+\) (.*)\n")
    guest = re.compile(rb"ikernel: app exit \(pid [0-9]+ " + path + rb"\) status (0|0x[0-9a-f]{1,4})\n")
    word = rb"(?:0|0x[0-9a-f]{1,16})"
    fault = re.compile(rb"ikernel: host fault signal \d{1,2} pc (" + word + rb") lr (" + word +
                       rb") addr " + word + rb" \(" + path + rb"\)\n")
    frame = re.compile(rb"  host frame (\d{1,2}) (" + word + rb")\n")
    faults = []
    trace = None
    totals = Counter()
    for line in event_lines(events):
        # signals.cpp prints PC and LR followed by up to twelve host
        # frames. AArch64 return addresses follow the call by four bytes.
        if trace is not None:
            more = frame.fullmatch(line)
            if more and int(more[1]) == len(trace) - 2 and len(trace) < 14:
                trace.append(int(more[2], 0) - 4)
                continue
            trace = None
        if not line.startswith(b"ikernel: "):
            continue
        if kernel is not None and len(faults) < 16 and (hit := fault.fullmatch(line)):
            trace = [int(hit[1], 0), int(hit[2], 0) - 4]
            faults.append((hit[3].decode("ascii"), trace))
            continue
        if stopped := guest.fullmatch(line):
            status = int(stopped[2], 0)
            if status & 0x7f:
                reason = "guest signal " + str(status & 0x7f)
            else:
                reason = "clean exit" if not status else "guest nonzero exit"
            totals[stopped[1].decode("ascii"), reason] += 1
            continue
        match = pattern.fullmatch(line)
        if not match:
            continue
        detail = match[2]
        if closing := re.fullmatch(rb"ended by pid [0-9]+ \((launchd|runningboardd|SpringBoard)\): signal 9", detail):
            reason = closing[1].decode("ascii") + " kill"
        elif signal_exit := re.fullmatch(rb"ended without notice: host signal ([1-9][0-9]?)", detail):
            reason = "host signal " + signal_exit[1].decode("ascii")
        elif detail.startswith(b"ended without notice: host signal "):
            reason = "host signal"
        elif detail.startswith(b"ended without notice: exit status "):
            reason = "host exit"
        elif detail.startswith(b"shed "):
            reason = "pressure"
        elif detail.startswith(b"idle-exit after "):
            reason = "idle"
        else:
            continue
        totals[match[1].decode("ascii"), reason] += 1
    totals.update(kernel_fault_locations(kernel, faults))
    return sorted(totals.items())


def settings_events(events):
    """Classify exits even if a busy guest has rotated past the panel's 256 KB tail."""
    path = rb"/(?:System/)?Applications/Preferences\.app/Preferences"
    base = rb"ikernel: (jetsam: )?pid [0-9]+ \(" + path + rb", host [0-9]+\) "
    parent = re.compile(base + rb"ended by pid [0-9]+ \(([^)]{1,64})\): signal ([0-9]{1,2})\n")
    memory = re.compile(base + rb"shed (?:suspended app )?at memory level [0-9]+ .*\n")
    signal = re.compile(base + rb"ended without notice: (host signal|exit status) ([0-9]{1,3})\n")
    normal = re.compile(rb"ikernel: app exit \(pid [0-9]+ " + path + rb"\) status (0|0x[0-9a-f]{1,4})\n")
    observed = set()
    for line in event_lines(events):
        if b"Preferences.app/Preferences" not in line:
            continue
        if m := parent.fullmatch(line):
            who = m[2] if m[2] in (b"runningboardd", b"SpringBoard", b"launchd", b"Preferences") else b"other"
            observed.add("guest " + who.decode("ascii") + " signal " + m[3].decode("ascii"))
        elif memory.fullmatch(line):
            observed.add("memory pressure")
        elif m := signal.fullmatch(line):
            observed.add(m[2].decode("ascii") + " " + m[3].decode("ascii"))
        elif m := normal.fullmatch(line):
            observed.add("wait status " + str(int(m[1], 0)))
    return sorted(observed)[:8]


def rendering_args(accelerated_apps, compositor=False):
    """Match the APK's CPU, apps-only or full composition environment."""
    # Kernel.java disables asynchronous layers when backboardd draws on
    # the CPU. In Gpu.addRenderingEnvironment the apps-only mode still
    # disables GPU RenderBox and compressed Core Animation image uploads.
    args = ["CA_VIBRANT_CLAMP_LIMIT=1"] if compositor else ["CA_DISABLE_ASYNCHRONOUS=1"]
    if accelerated_apps:
        args += ["CA_DISABLE_PRECOMPILED_PIPELINES=1", "CA_DISABLE_COMPRESSED_CG_IMAGES=1",
                 "RB_DISABLE_GPU=1", "CA_DISABLE_COMPUTE_BLUR=1", "CA_DISABLE_BACKDROP_COMPUTE=1",
                 "CA_DISABLE_COMPUTE_COPY_BASE_MIP=1", "CA_DISABLE_COMPUTE_DOWNSAMPLE_BLUR=1"]
    return [arg for entry in args for arg in ("--system-env", entry)]


def display_events(log):
    """Count display requests without retaining surface identifiers or log text."""
    with log.open("rb") as events:
        data = events.read(16 << 20)
    return tuple(data.count(tag) for tag in (b"frame: op=swap ", b"frame: op=present ",
                                              b"pipeline refused:", b"device's copy was not written"))


@contextlib.contextmanager
def gpu_session(work, enabled, compositor=False):
    """Use a focused GPU set, Android's apps mode, or full composition."""
    if not enabled:
        yield []
        return
    host = Path("build/gpu/offscreen/gpu-host").resolve(strict=True)
    address = Path(work) / "gpu"
    log = Path(work) / "gpu.log"
    env = {"PATH": os.defpath, "HOME": work, "TMPDIR": work, "LC_ALL": "C"}
    if os.getenv("VK_DRIVER_FILES"):
        env["VK_DRIVER_FILES"] = os.environ["VK_DRIVER_FILES"]
    with log.open("xb") as events:
        trace_frames = compositor and os.getenv("IDROID_STORE_QUIET") != "1"
        options = [] if compositor else ["--surface-ram", "256"]
        if trace_frames:
            options.append("--trace-frames")
        proc = subprocess.Popen([str(host), *options, str(address)],
                                cwd=work, env=env, start_new_session=True, stdin=subprocess.DEVNULL,
                                stdout=subprocess.DEVNULL, stderr=events)
    try:
        # The host binds before creating the graphics device. Starting
        # launchd on the bind alone races the Vulkan driver's first start.
        def ready():
            if not address.is_socket():
                return False
            with log.open("rb") as stream:
                return b"gpu-host: listening on " in stream.read(256 * 1024)

        if not wait_for(proc, 90, ready, "offscreen GPU"):
            raise RuntimeError("no offscreen GPU device")
        programs = ("cameracaptured", "DevRunner", "Preferences", "AppStore", "Camera")
        if compositor:
            # The Linux GPU host has no Android window. ikernel waits on
            # the render event and reads back the IOSurface on the panel link.
            print("Offscreen Vulkan host ready for system composition")
            yield ["--gpu", str(address)]
        elif os.getenv("IDROID_CAMERA_PROBE") == "1":
            # Gpu.Probe.APPS keeps only backboardd off the accelerator.
            # A small allowlist can omit media services used by
            # AVFoundation after discovering and configuring a camera.
            print("Offscreen Vulkan host ready for apps and media services")
            yield ["--gpu", str(address), "--gpu-not", "backboardd"]
        else:
            print("Offscreen Vulkan host ready for", *programs)
            yield ["--gpu", str(address), *(arg for name in programs for arg in ("--gpu-only", name))]
        if proc.poll() is not None:
            raise RuntimeError("offscreen GPU stopped during the iPhone session")
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        if trace_frames:
            print("Display events  swaps, presents, pipeline refusals, failed downloads", *display_events(log))


def boot(home, job, developer, offscreen, phase="standard"):
    # Always leave the old panel, GPU, DNS and camera contexts before
    # starting another boot. Propagate any second restart to the caller.
    try:
        return boot_once(home, job, developer, offscreen, phase)
    except RestartBeforeHome:
        marker = home / "ikernel.reboot"
        if marker.is_symlink() or (marker.exists() and not marker.is_file()):
            raise
        if marker.exists():
            with marker.open("rb") as stream:
                if stream.read(9) != b"restart\n":
                    raise
        print("iOS requested one restart before Home, keeping the same iPhone data")
        stop_previous_boot(home)
        marker.unlink(missing_ok=True)
        clear_boot_markers(home / "root/private/var/idroid")
    return boot_once(home, job, developer, offscreen, phase)


def boot_once(home, job, developer, offscreen, phase):
    kernel = home / "ikernel"
    root = home / "root"
    compositor = phase in ("store-prep", "store-gpu")
    full_gpu = compositor or phase == "finder" or os.getenv("IDROID_SYSTEM_GPU") == "1"
    capture = root / "private/var/idroid/session-capture"
    observe_dns = phase == "finder" or (compositor and os.getenv("IDROID_STORE_QUIET") != "1")
    dns = root / "private/var/idroid/session-dns" if observe_dns else None
    if offscreen:
        capture.parent.mkdir(mode=0o755, exist_ok=True)
        with capture.open("xb") as result:
            result.write(b"-" * len(CAPTURE_STAGES))
        if dns:
            dns.touch(mode=0o600, exist_ok=False)
    # Android starts CameraLink before the guest. Let the provider
    # negotiate its socket during boot and AVFoundation discovery too.
    full_hd = os.getenv("IDROID_CAMERA_FULL_HD") == "1"
    still = os.getenv("IDROID_CAMERA_STILL") == "1"
    if still and (not full_hd or os.getenv("IDROID_CAMERA_PROBE") != "1" or compositor or not offscreen):
        raise RuntimeError("Synthetic stills require the separate full HD CameraProbe session")
    bridge = iphone_camera.Camera(home / "camera.sock", full_hd, still) if offscreen else contextlib.nullcontext()
    with tempfile.TemporaryDirectory() as work, socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock, \
            gpu_session(work, offscreen, full_gpu) as gpu_args, bridge as camera, iphone_route.publish(home):
        address = Path(work) / "panel"
        # The optional wide boot is the Android 520 pt width at the
        # S23 Ultra screen ratio and 2x quality. Keep iPhone identity.
        if compositor:
            display = store_display()
        elif phase == "wide":
            display = "1040x2232@2"
        else:
            display = "1080x2316@3" if job or phase == "relaunch" else "1170x2532@3"
        args = [str(kernel), "--root", str(root), "--panel-port", "0", "--panel-socket",
                str(address), "--audio-socket", str(address.with_name("audio")),
                "--phone-display", display, *gpu_args, *rendering_args(offscreen, full_gpu), "/sbin/launchd"]
        trace_camera = offscreen and not compositor and os.getenv("IDROID_CAMERA_PROBE") == "1"
        if compositor and os.getenv("IDROID_STORE_QUIET") == "1":
            print("Store check  no syscall, developer activity or GPU frame trace")
        elif compositor or trace_camera:
            # The guest has no account. This log stays inside the temporary
            # directory and is never attached to CI or copied to Android.
            # Keep the same stderr collection for media errors during
            # product launches. Also count the store, account and
            # background transfer clients' system queries.
            services = compositor and (os.getenv("IDROID_STORE_PRODUCT") == "1"
                                       or os.getenv("IDROID_STORE_TRANSFER") == "1")
            selected = iphone_services.SERVICE_CLIENTS if services else iphone_services.STORE_TRACE_CLIENTS
            clients = "cameracaptured,CamRunner" if trace_camera else ",".join(selected)
            args[-1:-1] = ["--only", clients,
                           "--log", "trap,services" if services else "trap", "--guest-env", "OS_ACTIVITY_DT_MODE=1"]
        events = Path(work) / "events"
        checkpoints = []
        activity = iphone_services.ServiceActivity(root) if compositor else None
        def sample_services():
            label = checkpoints[-1][0] if checkpoints else "before launch"
            running, failures = activity.sample(event_lines, processes(kernel))
            print("Store process snapshot ", label, *running)
            print("Store failed lookups ", label, failures)

        def checkpoint(label):
            if compositor:
                stop = events.stat().st_size
                sample_services()
                checkpoints.append((label, stop))

        # ikernel reopens its log in append mode. Use the same mode for
        # stderr so it cannot overwrite the beginning of an earlier interval.
        fd = os.open(events, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_APPEND, 0o600)
        with os.fdopen(fd, "ab") as log:
            proc = subprocess.Popen(args, cwd=home, start_new_session=True, stdin=subprocess.DEVNULL,
                                    env={"PATH": os.defpath, "HOME": work, "TMPDIR": work, "LC_ALL": "C"},
                                    stdout=subprocess.DEVNULL, stderr=log)
        try:
            return inspect(proc, kernel, sock, address, job, developer, camera, phase, checkpoint)
        finally:
            print("Guest processes observed at exit", *sorted(processes(kernel)))
            print("Settings exit evidence", *(settings_events(events) or ("none",)))
            if compositor:
                sample_services()
                print("Store service diagnostics", store_trace(events, checkpoints) or "no recognized errors")
                print("Store service lookup counts", store_service_lookups(root, events))
                if dns:
                    print("Store DNS-SD replies", store_dns(dns))
                    dns.unlink(missing_ok=True)
            elif phase == "finder":
                print("App Finder  DNS-SD replies", store_dns(dns))
                dns.unlink(missing_ok=True)
            else:
                print("Account service lookup counts",
                      iphone_services.failed_lookups(root, event_lines, clients="account"))
            if camera is not None:
                if trace_camera:
                    print("Camera  service diagnostics", camera_error_signals(events) or "no recognized errors")
                    print("Camera  service lookup counts",
                          iphone_services.failed_lookups(root, event_lines, events, "camera"))
                print("Camera  provider event counts", camera_events(events) or "unavailable")
                print("Camera  provider stages", *camera_stages(capture))
                capture.unlink(missing_ok=True)
            for (service, reason), count in service_exits(events, kernel):
                print("Guest service exits", service, reason, count)
            subprocess.run(["java", "-cp", "build/session-tools", "dev.idroid.panel.StageLaunchProbe",
                            "--events", str(events)], check=False)
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(4)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


def stop_previous_boot(home):
    if (os.getenv("IDROID_TARGET") != "local" or not os.getenv("IDROID_LOCAL_DIR")
            or Path(os.environ["IDROID_LOCAL_DIR"]).resolve() != home):
        raise RuntimeError("expected the disposable local iPhone before reboot")
    subprocess.run(["bash", "-ec", ". scripts/device.sh; dkill"], check=True)
    if processes(home / "ikernel"):
        raise RuntimeError("guest still running before reboot")


def clear_boot_markers(state):
    for name in ("home-ready", "session-front", "session-service", "session-primary", "session-content",
                 "session-transport", "session-resolver", "session-launch", "session-group-launch"):
        (state / name).unlink(missing_ok=True)


def prepare_reboot(home, expected):
    # Keep the same data partition, preferences, app and Keychain databases.
    stop_previous_boot(home)
    var = home / "root/private/var"
    if expected is None:
        # The warm store check must remain separate from app lifecycle
        # tests. Missing and ambiguous markers both read as ?? there.
        if any((var / "mobile/Containers/Data/Application").glob("*/Documents/DevProbe-previous")):
            raise RuntimeError("unexpected app marker before first store launch")
    elif previous_session(var) != expected:
        raise RuntimeError("guest did not stop with the expected app markers")
    state = var / "idroid"
    if not (state / "home-ready").is_file():
        raise RuntimeError("missing Home notification for completed boot")
    clear_boot_markers(state)


def main():
    if (os.getenv("GITHUB_EVENT_NAME") != "workflow_dispatch" or os.getenv("IDROID_TARGET") != "local"
            or os.getenv("RUNNER_OS") != "Linux" or os.getenv("RUNNER_ARCH") != "ARM64"):
        sys.exit("Use the manual iPhone session check on a disposable ARM64 runner.")
    home = Path(os.environ["IDROID_LOCAL_DIR"]).resolve()
    var = home / "root/private/var"
    ready = var / "idroid/home-ready"
    if ready.exists() or processes(home / "ikernel"):
        sys.exit("Expected a fresh, stopped CI root.")
    offscreen = os.getenv("IDROID_SESSION_GPU") == "1"
    if os.getenv("IDROID_APP_FINDER") == "1":
        if not offscreen or any(os.getenv(key) == "1" for key in (
                "IDROID_VERIFY_STORE", "IDROID_STORE_COMPOSITOR", "IDROID_SYSTEM_GPU",
                "IDROID_IPA_LIFECYCLE", "IDROID_CAMERA_PROBE", "IDROID_WEB_CATALOG")):
            sys.exit("App Finder requires only the iPhone GPU session.")
        subprocess.run(["build/host/fwprep", "locale", "-root", str(home / "root"),
                        "-reducetransparency", "no"], check=True)
        missing, _ = boot(home, stage_probe(home, "AppFinder.ipa"), None, True, phase="finder")
        if missing:
            raise RuntimeError("unverified App Finder screens")
        return
    if os.getenv("IDROID_CAMERA_FULL_HD") == "1" and (not offscreen or os.getenv("IDROID_CAMERA_PROBE") != "1"):
        sys.exit("Full HD camera checks require iphone_gpu and camera_probe.")
    if os.getenv("IDROID_SYSTEM_GPU") == "1":
        if not offscreen or os.getenv("IDROID_STORE_COMPOSITOR") == "1" or os.getenv("IDROID_VERIFY_STORE") == "1":
            sys.exit("Full iPhone composition requires iphone_gpu without the optional store checks.")
        subprocess.run(["build/host/fwprep", "locale", "-root", str(home / "root"),
                        "-reducetransparency", "no"], check=True)
    comparison = os.getenv("IDROID_STOCK_STORE_JOB", "0")
    if comparison not in {"0", "1", "stock_store_job", "store_product_firmware", "commcenter",
                          "adprivacyd", "networkserviceproxy", "symptomsd"}:
        sys.exit("Unknown store comparison.")
    stock = comparison != "0"
    warm = os.getenv("IDROID_STORE_REBOOT") == "1"
    first = os.getenv("IDROID_STORE_AFTER_STOREKIT") == "1"
    quiet = os.getenv("IDROID_STORE_QUIET") == "1"
    if os.getenv("IDROID_STORE_OVERLAY") == "1" and not first:
        sys.exit("The StoreKit recommendation requires the storefront query before store launch.")
    if os.getenv("IDROID_STORE_SETTINGS") == "1" and os.getenv("IDROID_STORE_PRODUCT") != "1":
        sys.exit("The Settings comparison requires the TestFlight product link.")
    if os.getenv("IDROID_STORE_TRANSFER") == "1" and (not first or os.getenv("IDROID_STORE_OVERLAY") == "1"):
        sys.exit("The transfer comparison requires the storefront query without a recommendation.")
    # Hold the product link and trace constant while changing only the
    # original firmware job. Keep the Settings-first experiment separate.
    stock_product = (comparison in {"stock_store_job", "store_product_firmware"} and os.getenv("IDROID_STORE_PRODUCT") == "1"
                     and os.getenv("IDROID_STORE_SETTINGS") != "1")
    if comparison == "store_product_firmware" and not stock_product:
        sys.exit("The original startup policy comparison requires the TestFlight product link alone.")
    comparisons = (stock and not stock_product, warm, first, quiet, *(os.getenv(key) == "1" for key in STORE_LINKS),
                   os.getenv("IDROID_STORE_IPHONE14") == "1")
    if sum(comparisons) > 1:
        sys.exit("Choose only one store comparison.")
    if ((any(comparisons) or os.getenv("IDROID_STORE_SHEET") == "1") and
            os.getenv("IDROID_STORE_COMPOSITOR") != "1"):
        sys.exit("The App Store comparisons require the store compositor test.")
    if os.getenv("IDROID_STORE_COMPOSITOR") == "1":
        if (not offscreen or os.getenv("IDROID_VERIFY_STORE") != "1" or
                os.getenv("IDROID_CAMERA_PROBE") == "1" or os.getenv("IDROID_IPA_LIFECYCLE") == "1"):
            sys.exit("The store compositor test requires iphone_gpu and verify_store without other probes.")
        subprocess.run(["build/host/fwprep", "locale", "-root", str(home / "root"),
                        "-reducetransparency", "no"], check=True)
        if stock:
            subprocess.run(["./with-apfs.sh", "test", "-v", "-count=1", "-run", "^TestDisposableStoreJob$", "."],
                           cwd="tools/fwprep", check=True)
        if warm:
            boot(home, None, None, True, phase="store-prep")
            prepare_reboot(home, None)
            print("Store check  first store launch will be on the second boot")
        missing, _ = boot(home, None, None, True, phase="store-gpu")
        if missing:
            raise RuntimeError("unverified App Store compositor checks " + ", ".join(missing))
        return
    job = stage_probe(home)
    developer = stage_probe(home, "DevProbe.ipa")
    problems, _ = boot(home, job, developer, offscreen)
    prepare_reboot(home, "--")
    if os.getenv("IDROID_IPA_LIFECYCLE") == "1":
        print("Reopening both installed fixtures before the update")
        repeated, _ = boot(home, None, None, offscreen, phase="relaunch")
        problems.extend(repeated)
        prepare_reboot(home, "--")
    if offscreen and os.getenv("IDROID_VERIFY_STORE") == "1":
        # Repeat the UI checks with the APK's hardware graphics appearance.
        # The first boot uses the CPU compositor accessibility defaults.
        print("Checking the stock iPhone layout with system transparency enabled")
        subprocess.run(["build/host/fwprep", "locale", "-root", str(home / "root"),
                        "-reducetransparency", "no"], check=True)
    print("Rebooting the same iPhone root to verify application state")
    missing, try_wide = boot(home, None, None, offscreen)
    if try_wide:
        # The standard-size result remains a failure even if a larger
        # layout exposes the footer. Never retry after any Get tap.
        print("Store check  introduction persisted. Checking the widest phone layout")
        prepare_reboot(home, "++")
        wide_missing, _ = boot(home, None, None, offscreen, phase="wide")
        print("Store check  wide layout", *(wide_missing or ["verified"]))
    if missing or problems:
        raise RuntimeError("unverified iPhone checks " + ", ".join(missing + problems))


if __name__ == "__main__":
    main()
