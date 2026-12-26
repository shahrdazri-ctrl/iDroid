# SPDX-License-Identifier: GPL-3.0-or-later
"""Optional end-to-end checks for a disposable signed-out iPhone.

Only navigate an App Store tab or the single free TestFlight listing here.
First-run handling lives in iphone-session.py. All output consists of
fixed labels or counts.
"""
import http.client
import json
import re
import time
from urllib.request import HTTPRedirectHandler, Request, build_opener

TABS = ("today", "games", "apps", "arcade", "search")
BLOCK = frozenset(("connection-error", "retry", "sign-in-error", "loading", "update-text", "privacy-prompt",
                   "terms-text", "continue-text", "welcome-text", "whats-new-text", "sign-in", "store-account",
                   "store-intro", "ocr-error", "ocr-unavailable", "no-frame", "invalid-frame"))
BARRIERS = (
    ("account-required", ("sign in", "sign into", "apple account", "apple id", "password", "use existing",
                          "email or phone", "verification", "authentication")),
    ("confirmation", ("double click", "touch id", "face id", "confirm", "install", "authorize", "permission",
                      "family sharing", "ask to buy", "allow", "cancel", "not now")),
    ("terms-or-privacy", ("accept", "agree", "terms", "privacy policy", "turn on", "tracking", "decline")),
    ("payment", ("payment", "subscribe", "pay", "billing", "purchase", "free trial", "buy")),
    ("error", ("unable to", "failed", "error", "cannot", "could not", "try again")),
)


def is_free_testflight(data):
    if not isinstance(data, dict) or data.get("resultCount") != 1:
        return False
    items = data.get("results")
    if not isinstance(items, list) or len(items) != 1 or not isinstance(items[0], dict):
        return False
    item = items[0]
    return (item.get("trackId") == 899247664 and item.get("bundleId") == "com.apple.TestFlight"
            and item.get("trackName") == "TestFlight" and item.get("sellerName") == "Apple Inc."
            and item.get("artistName") == "Apple" and item.get("currency") == "USD"
            and type(item.get("price")) in (int, float) and item["price"] == 0)


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def free_listing():
    """One public, certificate-checked US catalog request. No redirects, cookies or Apple Account."""
    request = Request("https://itunes.apple.com/lookup?entity=software&id=899247664&country=us",
                      headers={"Accept": "application/json"})
    try:
        with build_opener(NoRedirects()).open(request, timeout=10) as response:
            if response.status != 200:
                return False
            raw = response.read(65537)
            return len(raw) <= 65536 and is_free_testflight(json.loads(raw))
    except (OSError, ValueError, RecursionError, http.client.HTTPException):
        return False


def barrier(flags, boxes):
    for flag in flags:
        if flag in BLOCK:
            return flag
    words = " " + " ".join(re.findall(r"[a-z0-9]+", " ".join(b[0] for b in boxes))) + " "
    for marker, phrases in BARRIERS:
        if any(" " + phrase + " " in words for phrase in phrases):
            return marker
    return None


def center(box, width, height):
    return ((box[1] + box[3] / 2) / width, (box[2] + box[4] / 2) / height)


def offline_catalog(flags, boxes):
    """A signed-out storefront error before any attempt to get an app."""
    if set(flags) not in ({"connection-error", "retry", "store-tabs"},
                          {"connection-error", "retry", "store-tabs", "store-text"}):
        return False
    # Require the error alone. Never retry a login or purchase.
    words = " " + " ".join(re.findall(r"[a-z0-9]+", " ".join(b[0] for b in boxes))) + " "
    return (barrier((), boxes) in (None, "error") and
            any(" " + text + " " in words for text in (
                "cannot connect", "unable to connect", "could not connect", "cannot load", "no internet")) and
            not any(" " + text + " " in words for text in (
                "account", "install", "get", "download", "password", "email", "code", "ok", "restore",
                "payment", "purchase", "order", "cancel", "verify", "proceed", "update", "try again later")))


def retry_point(flags, boxes, width, height):
    """Only the isolated Retry button above a visible navigation bar."""
    bar = tab_geometry(boxes, width, height)
    matches = [b for b in boxes if b[0] == "retry"]
    print("Store check  connection page", *sorted(bar),
          "one-retry" if len(matches) == 1 else "retry-unconfirmed")
    if not offline_catalog(flags, boxes) or not bar or len(matches) != 1:
        return None
    button = matches[0]
    x, y = center(button, width, height)
    if (button[5] < 85 or not .43 < x < .57 or not .34 < y < .82 or
            not .05 < button[3] / width < .23 or not .009 < button[4] / height < .042 or
            any(b is not button and abs(center(b, width, height)[1] - y) < .022 for b in boxes)):
        return None
    return x, y


def other_public_tab(a, b, width, height):
    """An empty Today page can fail independently of the Apps or Games feed."""
    if not offline_catalog(*a) or not offline_catalog(*b):
        return None
    left, right = (tab_geometry(boxes, width, height) for _, boxes in (a, b))
    # The normal bottom row must be intact, even on the error page.
    shared = {key for key in left if matching_point(left[key], right.get(key))}
    if len(shared) < 3:
        return None
    headings = {s[0] for _, boxes in (a, b) for s in boxes
                if s[0] in TABS and center(s, width, height)[1] < .28}
    for name in ("apps", "games"):
        if name in shared and name not in headings:
            return name, left[name]
    return None


def matching_bar(a, b, width, height):
    """Both readings must show the same five tabs in the expected order."""
    left, right = (tab_geometry(boxes, width, height) for _, boxes in (a, b))
    for bar in (left, right):
        if tuple(sorted(bar, key=bar.get)) != TABS or bar["search"][0] < .8:
            return None
    if not all(matching_point(left[key], right[key]) for key in TABS):
        return None
    return left


def search_tab(a, b, width, height):
    """Search has its own feed. Require all five tabs on the same empty page."""
    if not all(offline_catalog(*page) and not has_price(page[1]) for page in (a, b)):
        return None
    bar = matching_bar(a, b, width, height)
    if not bar:
        return None
    if any(box[0] == "search" and center(box, width, height)[1] < .84
           for _, boxes in (a, b) for box in boxes):
        return None
    return bar["search"]


def offline_search(flags, boxes, width, height):
    """The known TestFlight search field above an otherwise empty connection error."""
    if ("testflight-title" not in flags or has_price(boxes) or
            not offline_catalog(set(flags) - {"testflight-title"}, boxes)):
        return False
    title = [b for b in boxes if b[0] == "testflight"]
    retry = [b for b in boxes if b[0] == "retry"]
    if len(title) != 1 or len(retry) != 1 or min(title[0][5], retry[0][5]) < 85:
        return False
    rx, ry = center(retry[0], width, height)
    return (.025 < center(title[0], width, height)[1] < .3 and .43 < rx < .57 and .34 < ry < .82
            and not any(b[0] in TABS[:-1] and center(b, width, height)[1] < .84 for b in boxes))


def today_from_search(a, b, width, height):
    if not all(offline_search(*page, width, height) for page in (a, b)):
        return None
    bar = matching_bar(a, b, width, height)
    if not bar or bar["today"][0] >= .2:
        return None
    # Never send a touch if another label overlaps the tab on either reading.
    x, y = bar["today"]
    if any(label[0] != "today" and abs(center(label, width, height)[0] - x) < .08
           and abs(center(label, width, height)[1] - y) < .038
           for _, boxes in (a, b) for label in boxes):
        return None
    return bar["today"]


def tabs(flags, boxes, width, height):
    """Feature copy that happens to mention the tabs is not a navigation bar."""
    if "store-tabs" not in flags or barrier(flags, boxes):
        return {}
    return tab_geometry(boxes, width, height)


def tab_geometry(boxes, width, height):
    """Report a horizontal lower tab bar without endorsing it for navigation."""
    row = {}
    for box in boxes:
        label = box[0]
        if label not in TABS or box[5] < 81:
            continue
        x, y = center(box, width, height)
        if .845 < y < .979 and .028 < x < .972 and .006 < box[4] / height < .03:
            if label in row:
                return {}
            row[label] = (x, y)
    if len(row) < 3:
        return {}
    points = sorted(row.values())
    if any(b[0] - a[0] < .09 for a, b in zip(points, points[1:])):
        return {}
    ys = [p[1] for p in points]
    return row if max(ys) - min(ys) < .016 else {}


def catalog(flags, boxes, width, height):
    """Require a visible header and page content in addition to the bottom bar."""
    bar = tabs(flags, boxes, width, height)
    if not bar:
        return None
    labels = [b[0] for b in boxes if b[0] in bar and b[5] >= 85 and
              .047 < center(b, width, height)[1] < .27 and b[4] / height > .021]
    if len(labels) != 1 or labels[0] == "search":
        return None
    body = [b for b in boxes if b[5] > 74 and .25 < center(b, width, height)[1] < .82 and len(b[0]) > 1]
    return labels[0] if len(body) >= 5 else None


def has_price(boxes):
    return any(re.search(r"[$£€¥₹]|\d[.,]\d\d\b", b[0]) for b in boxes)


def get_point(flags, boxes, width, height):
    if barrier(flags, boxes) or not {"testflight-title", "get-button-text", "product-details"} <= set(flags):
        return None
    if {"garageband-title", "store-account", "catalog-text"} & set(flags):
        return None
    # Restrict to an individual product page, never an editorial link,
    # a search result, an ad, another app, a price or a confirmation.
    if has_price(boxes) or any(b[0] in ("ad", "sponsored") for b in boxes):
        return None
    title = [b for b in boxes if b[0] == "testflight"]
    offers = [b for b in boxes if b[0] == "get"]
    if len(title) != 1 or len(offers) != 1 or min(title[0][5], offers[0][5]) < 90:
        return None
    if not any(b[0] == "apple" and b[5] >= 85 and .05 < center(b, width, height)[1] < .6 for b in boxes):
        return None
    tx, ty = center(title[0], width, height)
    x, y = center(offers[0], width, height)
    if not (.22 < tx < .83 and .06 < ty < .32 and .19 < x < .77 and .035 < y - ty < .17 and
            y < .4 and abs(tx - x) < .26 and .036 < offers[0][3] / width < .21):
        return None
    if any(b[0] != "get" and abs(center(b, width, height)[1] - y) < .015 and
           abs(center(b, width, height)[0] - x) < .18 for b in boxes):
        return None
    return x, y


def matching_point(a, b):
    return a and b and all(abs(x - y) < .009 for x, y in zip(a, b))


def web_product(name, flags, boxes):
    """A search phrase or the Safari address bar alone never proves a listing."""
    taglines = {"testflight": "beta testing made simple", "garageband": "make great music anywhere"}
    if name not in taglines or barrier(flags, boxes):
        return False
    words = " " + " ".join(re.findall(r"[a-z0-9]+", " ".join(b[0].lower() for b in boxes if b[5] >= 60))) + " "
    words = words.replace(" test flight ", " testflight ").replace(" garage band ", " garageband ")
    return (" " + name + " " in words and " " + taglines[name] + " " in words
            and (" results for " in words or " view " in words))


def native_testflight_result(flags, boxes, width, height):
    """Distinguish a native result row from the typed query or a product page. No tap."""
    if ("testflight-title" not in flags or "search" not in tabs(flags, boxes, width, height)
            or "product-details" in flags or "garageband-title" in flags):
        return False
    titles = [b for b in boxes if b[0] == "testflight" and b[5] >= 85]
    if len(titles) < 2:
        return False
    # One occurrence can be the search field, the other must be in a
    # separate result with the app's subtitle. The search field may be
    # at the bottom on iOS versions with a floating tab bar.
    for box in titles:
        x, y = center(box, width, height)
        if not (.08 < x < .75 and .1 < y < .81 and
                any(abs(center(b, width, height)[1] - y) > .055 for b in titles)):
            continue
        line = [b for b in boxes if b[5] >= 70 and .009 < center(b, width, height)[1] - y < .067]
        words = " " + " ".join(re.findall(r"[a-z]+", " ".join(b[0] for b in line))) + " "
        if " beta testing made simple " in words:
            return True
    return False


def sheet_markers(boxes):
    """Identify the visible onboarding subject without returning any of its copy."""
    words = " " + " ".join(re.findall(r"[a-z]+", " ".join(b[0] for b in boxes if b[5] >= 60))) + " "
    for label, variants in (
            ("app-store", ("app store", "appstore")), ("game-center", ("game center",)),
            ("services", ("media services", "apple services")), ("store-account", ("apple account", "apple id")),
            ("terms", ("terms", "agree")), ("privacy", ("privacy", "your data")),
            ("discovery", ("personalized", "recommendations")), ("welcome", ("welcome",)),
            ("sign-in", ("sign in", "password")), ("notifications", ("notifications",)),
            ("purchases", ("purchases", "purchase")), ("continue", ("continue",)),
            ("testflight", ("testflight", "test flight")), ("beta", ("beta testing",))):
        if any(" " + v + " " in words for v in variants):
            yield label


def testflight_recommendation(flags, boxes, width, height):
    """Observe the bottom StoreKit card. Never return a tap target."""
    if (barrier(flags, boxes) or has_price(boxes)
            or not {"testflight-title", "get-button-text"} <= set(flags)
            or {"store-tabs", "product-details", "garageband-title"}.intersection(flags)):
        return False
    titles = [b for b in boxes if b[0] == "testflight"]
    buttons = [b for b in boxes if b[0] == "get"]
    if len(titles) != 1 or len(buttons) != 1 or min(titles[0][5], buttons[0][5]) < 85:
        return False
    tx, ty = center(titles[0], width, height)
    bx, by = center(buttons[0], width, height)
    return (.12 < tx < .65 and .68 < bx < .97 and .62 < ty < .97 and .62 < by < .97
            and abs(ty - by) < .047)


def read_twice(frames, active, read, action, ready, tries):
    """Keep the exact frame alongside the two readings for the pre-tap check."""
    for attempt in range(tries):
        if attempt:
            time.sleep(4)
        if frames.closed or not active():
            break
        frame = frames.last
        screens = inspect_page(frames, active, read, action, frame)
        if screens is None:
            break
        if screens and ready(*screens):
            return frame, screens
        if screens:
            for flags, boxes, width, height in screens:
                print("Store check  incomplete page", *(flags or ("no-markers",)),
                      "tabs", *sorted(tab_geometry(boxes, width, height)),
                      "category", catalog(flags, boxes, width, height) or "unconfirmed")
    return None


def inspect_page(frames, active, read, action, frame):
    if frames.closed or not frame or not active():
        return None
    records = []
    for mode in ("11", "6"):
        flags, boxes = read(action, frame, mode)
        width, height = frame[:2]
        print("Store check  inspecting", *(flags or ("no-markers",)), "header",
              *sorted({b[0] for b in boxes if b[0] in (*TABS, "testflight") and
                       center(b, width, height)[1] < .3}), "footer",
              *sorted({b[0] for b in boxes if b[0] in TABS and center(b, width, height)[1] > .83}))
        reason = barrier((f for f in flags if f != "loading"), boxes)
        if reason:
            print("Store check  waiting at", reason)
            return None
        if "loading" in flags:
            print("Store check  page loading")
            return []
        records.append((flags, boxes, *frame[:2]))
    if not active() or frames.closed or frames.last != frame:
        print("Store check  page changed during inspection")
        return []
    return records


def browse(frames, active, read, tap, *, tries=1):
    """Navigate one other category and verify that its heading and content loaded."""
    def loaded(a, b):
        return catalog(*a) and catalog(*a) == catalog(*b)

    result = read_twice(frames, active, read, b"I", loaded, tries)
    if not result:
        print("Store check  loaded category unconfirmed")
        return False
    frame, (a, b) = result
    source = catalog(*a)
    print("Store check  loaded category", source)
    left, right = tabs(*a), tabs(*b)
    for dest in ("apps", "games", "today"):
        if dest != source and matching_point(left.get(dest), right.get(dest)):
            if not active() or frames.closed or frames.last != frame:
                return False
            before = frames.count
            tap(left[dest])
            time.sleep(5)
            screens = read_twice(frames, active, read, b"I",
                                 lambda a, b: frames.count > before and catalog(*a) == catalog(*b) == dest, tries)
            if screens:
                print("Store check  second category loaded", dest)
                return True
            print("Store check  second category unconfirmed")
            return False
    print("Store check  no second navigation target")
    return False


def request_get(frames, active, read, tap, *, tries=1):
    """At most one user-authorized tap for Apple's free TestFlight app."""
    if not free_listing():
        print("Store check  TestFlight identity or zero price unverified")
        return False
    print("Store check  public US TestFlight price verified as zero")
    result = read_twice(frames, active, read, b"T",
                        lambda a, b: matching_point(get_point(*a), get_point(*b)), tries)
    if not result:
        return False
    frame, screens = result
    a, b = (get_point(*s) for s in screens)
    if not matching_point(a, b) or not active() or frames.closed or frames.last != frame:
        print("Store check  no unique free TestFlight Get button")
        return False
    tap(a)
    print("Store check  requested TestFlight with Get")
    return True
