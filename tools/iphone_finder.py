# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise only App Finder's own controls on a fresh guest. No Apple UI input."""
import http.client
from html.parser import HTMLParser
import json
import re
import time
from urllib.request import Request, build_opener

import iphone_store as store


def words(lines):
    return " ".join(re.findall(r"[a-z0-9]+", " ".join(lines).lower()))


class TodayText(HTMLParser):
    """Use text inside the US iPhone story links, never the site navigation or app lists."""
    def __init__(self):
        super().__init__()
        self.body = self.story = False
        self.copy_tag = None
        self.hidden = 0
        self.phrases = set()

    def handle_starttag(self, tag, attrs):
        if tag == "body":
            self.body = True
        if tag == "a":
            href = dict(attrs).get("href") or ""
            self.story = bool(re.fullmatch(r"(?:https://apps\.apple\.com)?/us/iphone/story/id[1-9][0-9]{0,11}", href))
            self.copy_tag = None
        if self.story and tag in ("p", "span") and {"title", "description"}.intersection(
                (dict(attrs).get("class") or "").split()):
            self.copy_tag = tag
        if tag in ("script", "style", "noscript", "svg"):
            self.hidden += 1

    def handle_endtag(self, tag):
        if tag == "body":
            self.body = self.story = False
        if tag == "a":
            self.story = False
        if tag in ("a", "body", self.copy_tag):
            self.copy_tag = None
        if tag in ("script", "style", "noscript", "svg"):
            self.hidden = max(0, self.hidden - 1)

    def handle_data(self, data):
        if not self.body or not self.copy_tag or self.hidden or len(self.phrases) >= 90 or len(data) > 175:
            return
        parts = words([data]).split()
        if len(parts) >= 3 and not set(parts).intersection(("apple", "iphone", "store", "copyright", "privacy")):
            # Safari can wrap or crop the top of a card. Keep each phrase
            # whole and in order, never collect matches across cards.
            for chunk in (parts[:4], parts[-4:]):
                phrase = " ".join(chunk)
                if len(phrase) >= 12 and len(self.phrases) < 90:
                    self.phrases.add(phrase)


def today_phrases():
    """An independent comparison. Do not save the page, cookies or titles."""
    url = "https://apps.apple.com/us/iphone/today"
    # Ask for Apple's iPhone layout. Desktop and mobile can feature
    # different lead stories at the same URL.
    request = Request(url, headers={
        "User-Agent": ("Mozilla/5.0 (iPhone; CPU iPhone OS 26_0 like Mac OS X) AppleWebKit/605.1.15 "
                       "(KHTML, like Gecko) Version/26.0 Mobile/15E148 Safari/604.1"),
        "Accept-Language": "en-US,en;q=0.9",
    })
    try:
        with build_opener(store.NoRedirects()).open(request, timeout=15) as reply:
            limit = 4 * 1024 * 1024
            data = reply.read(limit + 1)
            if reply.status != 200 or reply.url != url or len(data) > limit:
                return set()
        parser = TodayText()
        parser.feed(data.decode("utf-8"))
        parser.close()
        return parser.phrases
    except (OSError, ValueError, http.client.HTTPException):
        return set()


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


def read_rows(frame, mode, recognize):
    """Read listing titles separately from rank numbers and icons. Never locate controls here."""
    width, height, _, rgba = frame
    if width < 320 or height < 600 or len(rgba) != width * height * 4:
        return ()
    left, right = int(width * .266), int(width * .952)
    top, bottom = int(height * .229), int(height * .97)
    channel = 0 if mode == "red" else 1
    crop = b"".join(rgba[4 * (width * y + left) + channel:4 * (width * y + right):4]
                    for y in range(top, bottom))
    _, boxes = recognize(b"A", right - left, bottom - top, crop, "6" if channel == 0 else "11")
    return [(word, x + left, y + top, w, h, conf) for word, x, y, w, h, conf in boxes]


def read_story(frame, mode, recognize):
    """Read card copy separately from Safari's address bar. Never supply tap coordinates."""
    width, height, _, rgba = frame
    if width < 320 or height < 600 or len(rgba) != width * height * 4:
        return ()
    top, bottom = int(height * .22), int(height * .92)
    channel = 0 if mode == "red" else 1
    crop = rgba[4 * width * top + channel:4 * width * bottom:4]
    _, boxes = recognize(b"A", width, bottom - top, crop, "6")
    return [(word, x, y + top, w, h, conf) for word, x, y, w, h, conf in boxes]


def report(page, mode, boxes, width, height, names):
    """Only print counts and fixed labels. Do not report titles or arbitrary UI text."""
    body = [b for b in boxes if .24 < store.center(b, width, height)[1] < .97]
    text = " " + words(b[0] for b in boxes if b[5] >= 55) + " "
    print("App Finder  waiting for", page, "pass", mode, "body words", len(body),
          "confident", sum(b[5] >= 55 for b in body), "chart matches",
          sum(" " + name + " " in text for name in names),
          *(key.replace(" ", "-") for key in (
              "app finder", "free", "paid", "search", "quick searches", "us",
              "testflight", "garageband", "apple", "details", "requires", "loading",
              "try again", "couldn t load", "connection", "version", "category", "size",
              "app store", "open in app store", "apps apple com", "iphone catalog", "web",
              "apps", "games", "today", "safari", "view", "preview", "storekit") if " " + key + " " in text))
    if page in ("suggestions", "results", "open-store", "preview"):
        for name in ("testflight", "garageband", "apple", "free", "open", "preview", "storekit"):
            positions = [(int(10 * x), int(10 * y), int(b[5] // 10)) for b in boxes if words([b[0]]) == name
                         for x, y in [store.center(b, width, height)]]
            if positions:
                print("App Finder  layout", name, "column, row, confidence in tenths", positions[:4])


def locate(page, boxes, width, height, names, rows=None):
    """Require content unique to the expected screen before resolving any control."""
    def center(box):
        return store.center(box, width, height)

    def zone(top, bottom, source=boxes):
        return " " + words(b[0] for b in source if b[5] >= 55 and top < center(b)[1] < bottom) + " "

    def button(label, left, right, top, bottom):
        matches = [b for b in boxes if b[0] == label and b[5] >= 82
                   and left < center(b)[0] < right and top < center(b)[1] < bottom]
        return center(matches[0]) if len(matches) == 1 else None

    header = zone(0, .3)
    if page == "web-today":
        # No input under any circumstance once Safari has been requested.
        text = zone(.01, .99)
        cards = zone(.19, .95, boxes if rows is None else rows)
        return (" apps apple com " in text and " today " in text and " app finder " not in text and
                any(" " + phrase + " " in cards for phrase in names))
    if page == "web-menu":
        if " iphone catalog " not in zone(0, .56):
            return None
        points = [button(label, .15, .96, .05, .60) for label in ("today", "apps", "games")]
        if not all(points):
            return None
        (x, y), (u, v), (w, z) = points
        if max(x, u, w) - min(x, u, w) < .09 and .035 < v-y < .13 and .035 < z-v < .13:
            return x, y
        return None
    if page == "details":
        # The ordinary browsing test ends without a target here.
        text = zone(.05, .98)
        return (all(f" {s} " in text for s in ("app details", "testflight", "apple", "free", "version", "requires"))
                and (" open in app store " in text or (" category " in text and " size " in text)))
    if page in ("preview", "open-store"):
        # Separate opt-in comparisons. Tap only the identified control
        # inside App Finder. No input once the system owns the page.
        if (" app details " not in header or " open in app store " not in zone(.18, .54)
                or " preview with storekit " not in zone(.25, .65)
                or any(b[0] in ("get", "ad", "sponsored", "garageband") for b in boxes)
                or sum(b[0] == "testflight" for b in boxes) != 1):
            return None
        title = button("testflight", .24, .82, .11, .34)
        free = button("free", .24, .82, .14, .40)
        if not title or not free or not (.05 < free[1] - title[1] < .17 and " apple " in zone(title[1], free[1])):
            return None
        if page == "open-store":
            start = button("open", .10, .65, .18, .54)
            if not start or not .035 < start[1] - free[1] < .18 or store.has_price(boxes):
                return None
            row = sorted((b for b in boxes if abs(center(b)[1] - start[1]) < .018),
                         key=lambda b: center(b)[0])
            if [b[0] for b in row] != ["open", "in", "app", "store"] or min(b[5] for b in row) < 82:
                return None
            x = [center(b)[0] for b in row]
            middle = (x[1] + x[2]) / 2
            if (.35 < middle < .66 and .17 < x[3] - x[0] < .59
                    and " preview with storekit " in zone(start[1] + .025, start[1] + .18)):
                return middle, start[1]
            return None
        points = [button(s, .13, .90, .25, .65) for s in ("preview", "with", "storekit")]
        if not all(points):
            return None
        (x, y), (u, v), (w, z) = points
        if not (.075 < v - free[1] < .30 and .32 < u < .72 and x < u < w and .15 < w-x < .59
                and max(y, v, z) - min(y, v, z) < .015):
            return None
        if (store.has_price([b for b in boxes if center(b)[1] < v])
                or sum(b[0] == "preview" for b in boxes) != 1
                or any(b[0] not in ("preview", "with", "storekit") and
                       abs(center(b)[1] - v) < .018 and abs(center(b)[0] - u) < .24 for b in boxes)):
            return None
        return u, v
    if " app finder " not in header or " app details " in header:
        return None
    if page in ("free", "paid", "web"):
        body = zone(.21, .97, rows if rows is not None else boxes)
        if sum(" " + name + " " in body for name in names) < 3:
            return None
        if page == "web":
            return button("web", .51, .94, .025, .20)
        if page == "free":
            return button("paid", .36, .64, .10, .31)
        return button("search", .68, .96, .10, .31)
    body = zone(.17, .97)
    def labels(name, top, bottom):
        return sorted([center(b) for b in boxes if b[5] >= 55 and words([b[0]]) == name
                       and top < center(b)[1] < bottom], key=lambda p: p[1])

    titles = labels("testflight", .17, .70)
    if page == "suggestions" and len(titles) == 1:
        # The magnifier may join its caption in a single OCR token.
        # Require both fixed suggestions below the Quick Searches heading,
        # aligned as consecutive rows. No arbitrary search text is entered.
        x, y = titles[0]
        second = labels("garageband", .24, .81)
        if (.08 < x < .72 and .24 < y < .67 and len(second) == 1
                and abs(x - second[0][0]) < .10 and .04 < second[0][1] - y < .14
                and " quick searches " in zone(.17, y - .01)):
            return x, y
    if page == "results" and " quick searches " not in body and len(titles) == 2:
        # The field can extend into the results band. Distinguish it
        # from the first row by requiring the publisher below that row
        # and its price to the right, never the 'Top Free' control.
        field, (x, y) = titles
        prices = labels("free", y - .035, y + .065)
        if (.19 < x < .70 and .29 < y < .60 and .04 < y - field[1] < .19
                and " apple " in zone(y, y + .065) and len(prices) == 1
                and prices[0][0] > max(.6, x + .1)):
            return x, y
    return None


def check_page(frames, active, read, tap, page, names, recognize=None):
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
            if page not in ("details", "web-today"):
                # A chart can switch to the progress view between the two
                # reads. Only wait through loading if nothing else blocks
                # the screen. Discard both reads and never act on this frame.
                if store.barrier((f for f in flags if f != "loading"), boxes):
                    print("App Finder  observation stopped at a prompt or error")
                    return False
                if "loading" in flags:
                    break
            target = locate(page, boxes, *frame[:2], names)
            if not target and names and recognize and attempt >= 2:
                rows = (read_story if page == "web-today" else read_rows)(frame, mode, recognize)
                if page != "web-today" and store.barrier((), rows):
                    print("App Finder  observation stopped at a prompt or error")
                    return False
                # Controls must still come from the full screen and the same
                # read. Do not combine partial evidence from two title reads.
                target = locate(page, boxes, *frame[:2], names, rows)
                if not target and attempt in (2, 9):
                    report(page, mode + "-rows", rows, *frame[:2], names)
            if not target:
                if attempt in (2, 9):
                    report(page, mode, boxes, *frame[:2], names)
                    continue
                break
            points.append(target)
        if len(points) != 2 or frames.last != frame or frames.closed or not active():
            continue
        if page in ("details", "web-today"):
            return True
        if store.matching_point(*points) and active() and frames.last == frame and not frames.closed:
            tap(points[0])
            time.sleep(2)
            return True
    return False


def browse_web(frames, active, read, tap, recognize=None):
    return visit(frames, active, read, tap, recognize, ("web", "web-menu", "web-today"))


def browse(frames, active, read, tap, recognize=None):
    return visit(frames, active, read, tap, recognize, ("free", "paid", "suggestions", "results", "details"))


def visit(frames, active, read, tap, recognize, pages):
    before = -1
    for page in pages:
        if page in ("free", "paid", "web"):
            names = chart_names("free" if page == "web" else page)
        else:
            names = today_phrases() if page == "web-today" else set()
        if page in ("free", "paid", "web", "web-today") and len(names) < 3:
            print("App Finder  reference unavailable", page)
            return False
        for _ in range(8):
            if frames.closed or not active() or frames.count > before:
                break
            time.sleep(1)
        if frames.count <= before:
            print("App Finder  no new frame for", page)
            return False
        before = frames.count
        ok = check_page(frames, active, read, tap, page, names, recognize)
        print("App Finder ", page, "verified" if ok else "unconfirmed")
        if not ok:
            return False
    return True
