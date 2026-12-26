# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise only App Finder's own controls on a fresh guest. No Apple UI input."""
import http.client
import json
import re
import time
from urllib.request import build_opener

import iphone_store as store


def words(lines):
    return " ".join(re.findall(r"[a-z0-9]+", " ".join(lines).lower()))


def chart_names(kind):
    """Independently confirm the public US chart. Never output titles from the feed."""
    if kind not in ("free", "paid"):
        raise ValueError("unknown chart")
    url = f"https://rss.marketingtools.apple.com/api/v2/us/apps/top-{kind}/25/apps.json"
    try:
        with build_opener(store.NoRedirects()).open(url, timeout=12) as reply:
            payload = reply.read(768 * 1024 + 1)
            if reply.status != 200 or reply.url != url or len(payload) > 768 * 1024:
                return set()
        feed = json.loads(payload)["feed"]
        if feed["country"].lower() != "us" or not isinstance(feed["results"], list):
            return set()
        names = set()
        for row in feed["results"][:12]:
            if (not isinstance(row, dict) or row.get("kind") != "apps" or not isinstance(row.get("name"), str)
                    or not re.fullmatch(r"[1-9][0-9]{0,11}", str(row.get("id")))):
                continue
            name = words([row["name"]]).split()[:2]
            if len("".join(name)) >= 4:
                names.add(" ".join(name))
        return names
    except (AttributeError, KeyError, OSError, ValueError, TypeError, RecursionError, http.client.HTTPException):
        return set()


def locate(page, boxes, width, height, names):
    """Require content unique to the expected screen before resolving any control."""
    def center(box):
        return store.center(box, width, height)

    def zone(top, bottom):
        return " " + words(b[0] for b in boxes if b[5] >= 55 and top < center(b)[1] < bottom) + " "

    def button(label, left, right, top, bottom):
        matches = [b for b in boxes if b[0] == label and b[5] >= 82
                   and left < center(b)[0] < right and top < center(b)[1] < bottom]
        return center(matches[0]) if len(matches) == 1 else None

    header = zone(0, .3)
    if page == "details":
        # A final read is observation only. No target on any product page.
        text = zone(.05, .98)
        return all(f" {s} " in text for s in
                   ("app details", "testflight", "apple", "free", "open in app store", "version", "requires"))
    if " app finder " not in header or " app details " in header:
        return None
    if page in ("free", "paid"):
        body = zone(.21, .97)
        if sum(" " + name + " " in body for name in names) < 3:
            return None
        if page == "free":
            return button("paid", .36, .64, .10, .31)
        return button("search", .68, .96, .10, .31)
    body = zone(.17, .97)
    if page == "suggestions" and " quick searches " in body and " garageband " in body:
        return button("testflight", .08, .72, .24, .67)
    if page == "results" and " quick searches " not in body and " free " in body:
        # The field and the first product row must both contain the app name.
        title = button("testflight", .19, .70, .29, .6)
        if (title and body.split().count("testflight") >= 2 and " apple " in zone(title[1], title[1] + .065)
                and title[1] > .04 + min(center(b)[1] for b in boxes if b[0] == "testflight")):
            return title
    return None


def check_page(frames, active, read, tap, page, names):
    """Require two reads and the same frame and process before any touch."""
    for attempt in range(10):
        if attempt:
            time.sleep(2)
        if frames.closed or not active() or not frames.last:
            return False
        frame = frames.last
        points = []
        for mode in ("11", "red"):
            flags, boxes = read(b"A", frame, mode)
            # The read-only detail footer explains that Apple handles
            # sign-in. No control can ever be returned on that page.
            if page != "details" and store.barrier(flags, boxes):
                print("App Finder  observation stopped at a prompt or error")
                return False
            target = locate(page, boxes, *frame[:2], names)
            if not target:
                if attempt in (2, 9):
                    text = " " + words(b[0] for b in boxes if b[5] >= 55) + " "
                    print("App Finder  waiting for", page, "chart matches",
                          sum(" " + name + " " in text for name in names),
                          *(key.replace(" ", "-") for key in (
                              "app finder", "top free", "top paid", "search", "quick searches",
                              "testflight", "garageband", "apple", "details", "requires", "loading",
                              "try again", "couldn t load", "version") if " " + key + " " in text))
                break
            points.append(target)
        if len(points) != 2 or frames.last != frame or frames.closed or not active():
            continue
        if page == "details":
            return True
        if store.matching_point(*points) and active() and frames.last == frame and not frames.closed:
            tap(points[0])
            time.sleep(2)
            return True
    return False


def browse(frames, active, read, tap):
    before = -1
    for page in ("free", "paid", "suggestions", "results", "details"):
        names = chart_names(page) if page in ("free", "paid") else set()
        if page in ("free", "paid") and len(names) < 3:
            print("App Finder  public chart unavailable", page)
            return False
        for _ in range(8):
            if frames.closed or not active() or frames.count > before:
                break
            time.sleep(1)
        if frames.count <= before:
            print("App Finder  no new frame for", page)
            return False
        before = frames.count
        ok = check_page(frames, active, read, tap, page, names)
        print("App Finder ", page, "verified" if ok else "unconfirmed")
        if not ok:
            return False
    return True
