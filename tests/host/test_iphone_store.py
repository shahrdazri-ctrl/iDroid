# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic store screens and fake public results. Never open a store here."""
import contextlib
import io
import os
from pathlib import Path
import plistlib
import runpy
import sys
import tempfile
import unittest
from unittest import mock

with mock.patch.object(sys, "path", list(sys.path)):
    session = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/iphone-session.py"))
store = session["iphone_store"]


def box(text, x, y, width=70, h=24, confidence=98):
    return (text, x, y, width, h, confidence)


def page(boxes):
    return session["screen_flags"](b"T", " ".join(b[0] for b in boxes)), boxes


def category(name):
    return page([box(label, 45 + 145 * i, 1450) for i, label in enumerate(store.TABS)] +
                [box(name, 70, 144, 200, 57)] +
                [box(word, 55, 425 + 48 * i) for i, word in enumerate("a list of current featured apps".split())])


class StoreTest(unittest.TestCase):
    def setUp(self):
        self.frame = (800, 1600, 0, b"fixture")
        self.frames = mock.Mock(last=self.frame, closed=False, count=1)
        self.active = mock.Mock(return_value=True)
        self.tap = mock.Mock()
        self.title = box("testflight", 290, 145, 210, 46)
        self.get = box("get", 288, 307)
        self.product = [self.title, self.get, box("apple", 225, 214), box("ratings", 25, 560),
                        box("developer", 425, 560)]
        self.read = mock.Mock(return_value=page(self.product))
        self.output = io.StringIO()
        manager = contextlib.redirect_stdout(self.output)
        manager.__enter__()
        self.addCleanup(manager.__exit__, None, None, None)

    @staticmethod
    def search_page(name):
        label = {"testflight": "testflight beta testing made simple", "garageband": "garageband make great music anywhere"}
        words = ("results for " + name + " " + label[name] + " view").split()
        return page([box(word, 20, 10 + i * 50) for i, word in enumerate(words)])

    def test_web_search_requires_listing_and_its_own_subtitle(self):
        flight = self.search_page("testflight")
        self.assertTrue(store.web_product("testflight", *flight))
        self.assertTrue(store.web_product("garageband", *self.search_page("garageband")))
        for name in ("garageband", "unknown"):
            self.assertFalse(store.web_product(name, *flight))
        for bad in (flight[1][:3], flight[1][3:-1], flight[1] + [box("password", 5, 5)],
                    [(*b[:5], 10) if b[0] == "testing" else b for b in flight[1]]):
            self.assertFalse(store.web_product("testflight", *page(bad)))

    def test_native_result_needs_the_query_subtitle_and_search_navigation(self):
        tabs = [box(name, 45 + 145 * i, 1450) for i, name in enumerate(store.TABS)]
        title = box("testflight", 200, 475, 191, 35)
        query = box("testflight", 55, 89, 140)
        subtitle = [box(word, 208 + i * 76, 518) for i, word in enumerate("beta testing made simple".split())]
        check = lambda labels: store.native_testflight_result(*page(labels), *self.frame[:2])
        listing = tabs + [query, title] + subtitle
        self.assertTrue(check(listing))
        for rejected in (tabs + [query], [query, title] + subtitle, tabs + [title] + subtitle,
                         tabs[:-1] + [query, title] + subtitle, listing[:-1], self.product + tabs,
                         listing + [box("password", 25, 150)], listing + [box("ratings", 32, 178)],
                         tabs + [query, box("testflight", 87, 92)] + subtitle):
            self.assertFalse(check(rejected))

    @mock.patch("time.sleep")
    def test_search_first_confirms_app_store_and_a_fresh_frame_before_navigation(self, _):
        launch = session["launch"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local", RUNNER_OS="Linux",
                   RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1", IDROID_STORE_SEARCH="1",
                   IDROID_STORE_COMPOSITOR="1")
        with tempfile.TemporaryDirectory() as work, mock.patch.dict(os.environ, env, clear=True):
            kernel = Path(work) / "ikernel"
            marker = kernel.parent / "root/private/var/idroid/session-web-testflight"
            marker.parent.mkdir(parents=True)
            def consume(proc, timeout, opened):
                nonlocal front
                self.assertEqual(marker.read_bytes(), b"")
                front = destination
                self.assertFalse(opened())
                marker.unlink()
                self.assertFalse(opened())
                self.frames.count += 1
                return opened()
            observe = mock.Mock()
            command = mock.Mock()
            with mock.patch.dict(launch.__globals__, foreground=lambda kernel, target: front == target,
                                 processes=lambda kernel: {"AppStore"} if front == b"I" else set(),
                                 wait_for=consume, observe_screen=observe, command=command):
                args = (None, kernel, None, self.frames, "AppStore", b"I")
                for destination in (b"U", b"I"):
                    front = b"-"
                    self.assertEqual(launch(*args, first_link=True), destination == b"I")
                    self.assertFalse(marker.exists())
                observe.assert_called_once()
                front = b"-"
                with mock.patch.dict(os.environ, IDROID_STORE_PRODUCT="1"):
                    with self.assertRaises(RuntimeError):
                        launch(*args, first_link=True)
                    marker = marker.with_name("session-https-testflight")
                    with mock.patch.dict(os.environ, IDROID_STORE_SEARCH="0"):
                        self.assertTrue(launch(*args, first_link=True))
                        self.assertFalse(marker.exists())
                front = b"-"
                with mock.patch.dict(os.environ, IDROID_STORE_APPS="1"):
                    with self.assertRaises(RuntimeError):
                        launch(*args, first_link=True)
                    marker = marker.with_name("session-https-apps")
                    with mock.patch.dict(os.environ, IDROID_STORE_SEARCH="0"):
                        stale = marker.with_name("session-https-testflight")
                        stale.touch()
                        with self.assertRaises(RuntimeError):
                            launch(*args, first_link=True)
                        stale.unlink()
                        self.assertTrue(launch(*args, first_link=True))
                        self.assertFalse(marker.exists())
                marker = marker.with_name("session-web-testflight")
                for front in (b"I", b"U", b"P"):
                    with self.assertRaises(RuntimeError):
                        launch(*args, first_link=True)
                front = b"-"
                for key in env:
                    with mock.patch.dict(os.environ, {key: "0"}), self.assertRaises(RuntimeError):
                        launch(*args, first_link=True)
                self.assertFalse(marker.exists())
                command.assert_not_called()

    @mock.patch("time.sleep")
    def test_web_catalog_needs_safari_and_two_matching_readings_without_tapping(self, _):
        observe = session["web_catalog"]
        flight, garage = self.search_page("testflight"), self.search_page("garageband")
        front = b"U"
        env = dict(IDROID_WEB_CATALOG="1", IDROID_VERIFY_STORE="0", IDROID_STORE_COMPOSITOR="0")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(session["panel"], "touch") as touch:
            kernel = Path(tmp) / "ikernel"
            markers = Path(tmp) / "root/private/var/idroid"
            markers.mkdir(parents=True)
            requests = []
            def consume(proc, _, opened):
                path, = markers.glob("session-web-*")
                requests.append(path.name)
                path.unlink()
                self.frames.count += 1
                return opened()
            def trial():
                with mock.patch.dict(observe.__globals__, home_button=mock.Mock(), wait_for=consume,
                                     foreground=lambda kernel, app: app == front, read_panel=self.read):
                    observe(None, kernel, None, self.frames)
            for key, bad in (("IDROID_WEB_CATALOG", "0"), ("IDROID_VERIFY_STORE", "1"),
                             ("IDROID_STORE_COMPOSITOR", "1")):
                with mock.patch.dict(os.environ, {key: bad}), self.assertRaises(RuntimeError):
                    trial()
            self.read.side_effect = [flight, flight, garage, garage]
            trial()
            self.assertEqual(requests, ["session-web-testflight", "session-web-garageband"])
            self.assertEqual(self.output.getvalue().count("Safari listing verified"), 2)
            front = b"I"
            trial()
            self.assertEqual(self.output.getvalue().count("opened App Store"), 2)
            front = b"U"
            self.read.side_effect = [flight, garage] * 16
            trial()
            self.assertEqual(self.output.getvalue().count("Safari listing verified"), 2)
            touch.assert_not_called()

    def test_official_free_listing_only(self):
        app = dict(trackId=899247664, bundleId="com.apple.TestFlight", trackName="TestFlight",
                   artistName="Apple", sellerName="Apple Inc.", currency="USD", price=0.0)
        self.assertTrue(store.is_free_testflight({"resultCount": 1, "results": [app]}))
        for patch in ({"price": False}, {"price": "0.00"}, {"price": 1}, {"price": None},
                      {"trackId": 123}, {"sellerName": "Unknown"}, {"artistName": "apple"},
                      {"currency": "EUR"}, {"trackName": "Other"}, {"bundleId": "example.app"}):
            self.assertFalse(store.is_free_testflight({"resultCount": 1, "results": [{**app, **patch}]}))
        for result in (None, [], {"results": [app]}, {"resultCount": 1, "results": [app, app]},
                       {"resultCount": 1, "results": [None]}):
            self.assertFalse(store.is_free_testflight(result))

    def test_feature_text_never_becomes_a_tab_bar(self):
        pos = session["store_tab_position"]
        copy = [box(label, 95, 110 + 52 * i) for i, label in enumerate(
                "what's new on the app store purchases notifications games search apps".split())]
        self.assertEqual(pos(copy, 800, 1600), "feature-description")
        self.assertEqual(pos(copy[:-1], 800, 1600), "unconfirmed")
        self.assertEqual(pos(copy + [box("today", 85, 1490)], 800, 1600), "lower-labels")
        behind_sheet = copy + category("today")[1]
        self.assertEqual(pos(behind_sheet, 800, 1600), "aligned-bottom-row")
        self.assertFalse(store.tabs(*page(behind_sheet), 800, 1600))
        self.assertIsNone(store.catalog(*page(behind_sheet), 800, 1600))

    def test_no_tap_on_prompt_ambiguity_or_price(self):
        for extra in ("subscribe", "pay", "install", "terms", "sign in", "apple account",
                      "double click", "allow", "confirm", "cancel", "free trial", "verification",
                      "welcome", "get", "testflight", "sponsored", "$2.99", "€0,99", "unable to connect",
                      "private@example.com sign in", "what's new on the app store"):
            boxes = self.product + [box(w, 375, 618) for w in extra.split()]
            self.assertIsNone(store.get_point(*page(boxes), 800, 1600), extra)
        for bad in (box("get", 300, 1200), box("get", 287, 309, confidence=81), box("open", 290, 304)):
            self.assertIsNone(store.get_point(*page([self.title, bad, *self.product[2:]]), 800, 1600))
        self.assertIsNone(store.get_point(*page(self.product[:2] + self.product[3:]), 800, 1600))
        self.assertIsNone(store.get_point(*page(self.product + [box("label", 370, 307)]), 800, 1600))

    def test_one_tap_requires_free_official_data_and_stable_product(self):
        def check():
            return store.request_get(self.frames, self.active, self.read, self.tap)
        with mock.patch.object(store, "free_listing", return_value=False):
            self.assertFalse(check())
            self.read.assert_not_called()
        with mock.patch.object(store, "free_listing", return_value=True):
            self.assertTrue(check())
            self.tap.assert_called_once_with((323 / 800, 319 / 1600))
            self.tap.reset_mock()
            self.read.side_effect = [page(self.product), page(self.product + [box("payment", 40, 64)])]
            self.assertFalse(check())
            self.read.side_effect = [page(self.product), page([self.title, box("get", 338, 307), *self.product[2:]])]
            self.assertFalse(check())
            def changing(*args):
                self.frames.last = (800, 1600, 1, b"changed")
                return page(self.product)
            self.read.side_effect = changing
            self.assertFalse(check())
            self.active.return_value = False
            self.assertFalse(check())
            self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_no_tap_on_a_new_frame_during_the_final_foreground_check(self, _):
        for action, view in ((store.browse, category("today")), (store.request_get, page(self.product))):
            for change_at in (1, 2):
                checks = 0
                def change():
                    nonlocal checks
                    if self.read.call_count == 2:
                        checks += 1
                        if checks == change_at:
                            self.frames.last = (800, 1600, 2, b"unread prompt")
                    return True
                self.frames.last = self.frame
                self.read.reset_mock()
                self.read.return_value = view
                with mock.patch.object(store, "free_listing", return_value=True):
                    self.assertFalse(action(self.frames, change, self.read, self.tap))
                self.assertEqual(checks, change_at)
                self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_browsing_requires_two_different_loaded_categories(self, _):
        def tap(point):
            self.frames.count += 1
        self.tap.side_effect = tap
        first, second = category("today"), category("apps")
        self.read.side_effect = [first, first, second, second]
        self.assertTrue(store.browse(self.frames, self.active, self.read, self.tap))
        self.tap.assert_called_once()
        self.read.side_effect = [first] * 4
        self.assertFalse(store.browse(self.frames, self.active, self.read, self.tap))
        self.tap.reset_mock()
        for bad in (page(first[1] + [box("welcome", 35, 400)]),
                    page(first[1][:5]), page(first[1][:-2]),
                    page([box(w, 80, 200) for w in store.TABS]),
                    page(first[1] + [box("apps", 80, 1470)])):
            self.read.side_effect = [bad, bad]
            self.assertFalse(store.browse(self.frames, self.active, self.read, self.tap))
            self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_loading_retries_do_not_repeat_taps_or_skip_prompts(self, _):
        def tap(point):
            self.frames.count += 1
        self.tap.side_effect = tap
        first, second = category("today"), category("apps")
        self.read.side_effect = [(("loading",), []), first, first, first, first, second, second]
        self.assertTrue(store.browse(self.frames, self.active, self.read, self.tap, tries=3))
        self.tap.assert_called_once()
        self.tap.reset_mock()
        with mock.patch.object(store, "free_listing", return_value=True):
            self.read.side_effect = [((), []), ((), []), page(self.product), page(self.product)]
            self.assertTrue(store.request_get(self.frames, self.active, self.read, self.tap, tries=3))
            self.tap.assert_called_once()
            self.tap.reset_mock()
            self.read.side_effect = [(("loading", "sign-in"), []), page(self.product), page(self.product)]
            self.assertFalse(store.request_get(self.frames, self.active, self.read, self.tap, tries=3))
            self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_disposable_store_declines_only_an_explicit_personalization_option_once(self, _):
        check = session["store_first_run"]
        frame = (800, 1600, 0, b"\xff" * (800 * 1600 * 4))
        self.frames.last = frame
        env = dict(IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1",
                   GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
        def line(label, y):
            return [box(t, 400 + (i - len(label.split()) / 2) * 115, y, 110, 35)
                    for i, t in enumerate(label.split())]
        prompt = line("personalized ads", 200) + line("app store", 450)
        on = line("turn on personalized ads", 1230)
        off = line("turn off personalized ads", 1360)
        full = page(prompt + on + off)
        begin = page(line("what's new on the app store", 200) + line("continue", 1330))
        with mock.patch.dict(check.__globals__, recognize=lambda *_: ((), [])), \
                mock.patch.dict(os.environ, env, clear=True):
            for key in env:
                with mock.patch.dict(os.environ, {key: "0"}):
                    self.assertFalse(check(self.frames, self.active, self.read, self.tap))
            self.read.assert_not_called()
            self.read.side_effect = [begin, full, full, full, category("today")]
            self.assertTrue(check(self.frames, self.active, self.read, self.tap))
            self.tap.assert_called_once_with(((170 + 625) / 1600, 1377.5 / 1600))
            self.tap.reset_mock()
            for other in (prompt + on, prompt + off + off, prompt + line("turn off personalized ads", 480),
                          prompt + line("turn off personalized ads now", 1360), prompt + off + line("agree", 800),
                          prompt + off + line("sign in", 660), prompt + off + line("allow tracking", 650),
                          prompt + off + line("accept terms", 600), prompt + off + line("payment", 500)):
                self.read.side_effect = [full, page(other)]
                self.assertFalse(check(self.frames, self.active, self.read, self.tap))
            def changed(*args):
                self.frames.last = (*frame[:2], self.frames.last[2] + 1, frame[3])
                return full
            self.read.side_effect = changed
            self.assertFalse(check(self.frames, self.active, self.read, self.tap))
            self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_one_retry_after_persistent_informational_sheet_only(self, _):
        check = session["store_first_run"]
        env = dict(IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1",
                   GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
        title = [box(t, 80 + 98*i, 166) for i, t in enumerate("what's new on the app store".split())]
        welcome = page(title + [box("continue", 352, 1416, 96, 38)])
        with mock.patch.dict(os.environ, env, clear=True):
            # A tap in this step is a single recovery attempt. Do not
            # repeat it if a busy compositor still shows the same sheet.
            self.read.return_value = welcome
            with mock.patch("time.monotonic", side_effect=[1, 10, 15, 16]):
                self.assertFalse(check(self.frames, self.active, self.read, self.tap))
                self.tap.assert_called_once_with((.5, 1435/1600))
            self.tap.reset_mock()
            for extra in ("terms", "purchase", "install", "payment", "privacy", "continue", "allow",
                          "sign in", "get", "agree", "verification", "apple account", "buy", "$1.99", "2,99"):
                unsafe = page(welcome[1] + [box(s, 370, 961) for s in extra.split()])
                self.read.side_effect = [welcome, welcome, unsafe, category("apps")]
                with mock.patch("time.monotonic", side_effect=[1, 18]):
                    check(self.frames, self.active, self.read, self.tap)
                self.assertEqual(0, self.tap.call_count, extra)
            self.read.side_effect = [welcome, welcome, page(title + [box("continue", 352, 1190, 96, 38)]),
                                     category("apps")]
            with mock.patch("time.monotonic", side_effect=[1, 16]):
                check(self.frames, self.active, self.read, self.tap)
            self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_retry_once_only_on_a_confirmed_empty_catalog(self, _):
        check = session["store_first_run"]
        env = dict(IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1",
                   GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
        tabs = category("today")[1][:5]
        error = [box("cannot", 263, 600), box("connect", 342, 600), box("retry", 365, 799)]
        failed = page(error + tabs)
        with mock.patch.dict(os.environ, env, clear=True):
            self.read.side_effect = [failed, failed, category("today")]
            self.assertTrue(check(self.frames, self.active, self.read, self.tap))
            self.tap.assert_called_once_with((.5, 811 / 1600))
            self.tap.reset_mock()
            self.read.side_effect = [failed] * 8
            self.assertTrue(check(self.frames, self.active, self.read, self.tap))
            self.assertEqual(self.tap.call_args_list, [mock.call((.5, 811/1600)),
                                                       mock.call((370/800, 1462/1600)),
                                                       mock.call((660/800, 1462/1600))])
            self.tap.reset_mock()
            for unsafe in ("sign in", "agree", "cancel", "purchase", "payment", "apple account", "confirm",
                           "install", "retry", "verify", "get", "password", "continue", "download"):
                other = page(error + tabs + [box(t, 80, 800) for t in unsafe.split()])
                self.read.side_effect = [failed, other]
                check(self.frames, self.active, self.read, self.tap)
            for bad in (box("retry", 270, 799), box("retry", 365, 150),
                        box("retry", 365, 799, confidence=40), box("retry", 365, 850)):
                self.read.side_effect = [failed, page(error[:2] + tabs + [bad])]
                check(self.frames, self.active, self.read, self.tap)
            self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_transient_first_launch_copy_is_not_a_ready_store(self, _):
        check = session["store_first_run"]
        env = dict(IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1",
                   GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
        transient = page([box("today", 30, 130), box("apps", 50, 830), box("search", 640, 1450)])
        with mock.patch.dict(os.environ, env, clear=True):
            self.read.side_effect = [transient, page([box("app", 250, 80), box("store", 330, 80)]),
                                     ((), []), page([box("sign", 60, 240), box("in", 145, 240)])]
            self.assertFalse(check(self.frames, self.active, self.read, self.tap))
            self.tap.assert_not_called()

    def test_alternative_tab_requires_a_shared_row_and_two_matching_error_screens(self):
        tabs = category("today")[1][:5]
        error = [box("cannot", 263, 600), box("connect", 342, 600), box("retry", 365, 799)]
        failed = page(error + tabs)
        for heading, expected in (("apps", "games"), ("games", "apps"), ("today", "apps")):
            other = page([box(heading, 50, 155)] + error + tabs)
            self.assertEqual(store.other_public_tab(failed, other, 800, 1600)[0], expected)
        for other in (page(error + tabs[:2]), category("apps"), page(tabs + error + [box("payment", 200, 130)]),
                      page(error + [box(t, x+20, y) for t, x, y, *_ in tabs])):
            self.assertIsNone(store.other_public_tab(failed, other, 800, 1600))

    def test_search_requires_the_full_ordered_bar_on_an_empty_page(self):
        tabs = category("today")[1][:5]
        error = [box("cannot", 263, 600), box("connect", 342, 600), box("retry", 365, 799)]
        failed = page(error + tabs)
        self.assertEqual(store.search_tab(failed, failed, 800, 1600), (660/800, 1462/1600))
        for boxes in (tabs[1:], tabs[:-1], tabs + [box("search", 35, 120)],
                      tabs + [box("get", 240, 500)], tabs + [box("€1.99", 40, 410)],
                      [box("games", 45, 1450), box("today", 190, 1450)] + tabs[2:],
                      [box(t, x+20, y) for t, x, y, *_ in tabs]):
            other = page(error + boxes)
            self.assertIsNone(store.search_tab(failed, other, 800, 1600))
            self.assertIsNone(store.search_tab(other, failed, 800, 1600))

    @mock.patch("time.sleep")
    def test_today_after_search_needs_only_an_empty_stable_search_error(self, _):
        check = session["check_today_after_search"]
        env = dict(IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1", IDROID_STORE_SEARCH="1",
                   GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
        tabs = category("today")[1][:5]
        error = [box("cannot", 263, 600), box("connect", 342, 600), box("retry", 365, 799)]
        query = box("testflight", 107, 153, 130)
        failed = page([query] + error + tabs)
        checkpoint = mock.Mock()
        args = self.frames, self.active, self.read, self.tap, checkpoint
        with mock.patch.dict(os.environ, env, clear=True):
            self.read.return_value = failed
            for key in env:
                with mock.patch.dict(os.environ, {key: "0"}):
                    self.assertFalse(check(*args))
            self.read.assert_not_called()
            self.assertTrue(check(*args))
            self.tap.assert_called_once_with((80/800, 1462/1600))
            checkpoint.assert_called_once_with("Today after search")
            self.tap.reset_mock()
            self.assertFalse(store.offline_catalog(*failed))
            for labels in (error + tabs, [query] + error + tabs[1:], [query] + tabs, [query] + error + tabs +
                           [box("ads", 43, 1441)], [query, query] + error + tabs,
                           [box("testflight", 100, 550)] + error + tabs,
                           [query] + error + [box(s, x+18, y) for s, x, y, *_ in tabs]):
                self.read.side_effect = [failed, page(labels)]
                self.assertFalse(check(*args))
            for term in ("install", "get", "continue", "profile account", "agree", "terms", "sign in",
                         "payment", "confirm", "developer", "apple account", "$0.99", "retry", "password"):
                other = page(failed[1] + [box(t, 76, 630) for t in term.split()])
                self.read.side_effect = [failed, other]
                self.assertFalse(check(*args), term)
            self.read.side_effect = [failed, failed]
            checkpoint.side_effect = lambda *_: setattr(self.frames, "last", (*self.frame[:2], 1, b"other"))
            self.assertFalse(check(*args))
            self.tap.assert_not_called()

    def test_store_service_error_signals_never_export_guest_text(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(b"ikernel:   write fd 2: private@example.com NSURLErrorDomain Code=-1003 \n"
                             b"ikernel: [pid 8 fd 2] AMSErrorDomain Code=-1202 http://example.invalid\n"
                             b"ikernel:   write fd 1: ASDErrorDomain\n"
                             b"ikernel:   writev fd 1: ASDErrorDomain\n"
                             b"ikernel:   writev fd 2: private AMSErrorDomain\n"
                             b"private payload ASDErrorDomain\n"
                             b"ikernel:   write fd 2: NSURLErrorDomain Code=-12020\n")
            self.assertEqual(session["store_error_signals"](path),
                             [("AMSErrorDomain", 2), ("AMSErrorDomain -1202", 1),
                              ("ASDErrorDomain", 1), ("NSURLErrorDomain", 2),
                              ("host not found", 1), ("stderr records", 4)])

    def test_store_service_codes_are_bounded_and_require_a_known_domain(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(b"Error Domain=ASDErrorDomain Code=509 private message\n"
                             b"NSCocoaErrorDomain Code=4099, name=secret\n"
                             b"AMSErrorDomain Code=123456\n"
                             b"AMSErrorDomain Code=31@example.invalid\n"
                             b"UnknownDomain Code=123\n")
            self.assertEqual(session["store_error_signals"](path),
                             [("AMSErrorDomain", 2), ("ASDErrorDomain", 1), ("ASDErrorDomain 509", 1),
                              ("NSCocoaErrorDomain", 1), ("NSCocoaErrorDomain 4099", 1)])

    def test_store_intervals_partition_complete_records_and_report_only_fixed_signals(self):
        boot = b"[pid 3 fd 2] No Active Account private@example.invalid\n"
        launch = b"NSPOSIXErrorDomain Code=19 No such device https://private.invalid\n"
        retry = b"[4] connectx(0x8, 0xabcdf, 0, 0) = errno 0x24\n"
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(boot + launch + retry)
            report = io.StringIO()
            with contextlib.redirect_stdout(report):
                totals = session["store_trace"](path, [("store launch", len(boot)),
                                                        ("catalog retry", len(boot + launch))])
            self.assertEqual(totals, session["store_error_signals"](path))
            self.assertIn(("stderr records", 1), totals)
            lines = report.getvalue().splitlines()
            self.assertEqual(len(lines), 3)
            self.assertIn("before launch [('no active account', 1)]", lines[0])
            self.assertIn("store launch [('NSPOSIXErrorDomain', 1)", lines[1])
            self.assertIn("('no such device', 1)", lines[1])
            self.assertIn("catalog retry [('connectx pending', 1)]", lines[2])
            for secret in ("private", "example.invalid", "0xabcdf", "https:", "pid", "fd 2"):
                self.assertNotIn(secret, report.getvalue())

    def test_store_intervals_drop_partial_long_and_incomplete_records(self):
        records = session["event_lines"]
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(b"first\nsecret NSURLErrorDomain Code=-999\nnext\n" + b"x" * 7999 +
                             b"AMSErrorDomain\nend\ntail")
            self.assertEqual(list(records(path, 0, 13)), [b"first\n"])
            self.assertEqual(list(records(path, 13)), [b"next\n", b"end\n"])
            self.assertEqual(list(records(path, 6, 6)), [])
            self.assertEqual(list(records(path, 6, 40)), [b"secret NSURLErrorDomain Code=-999\n"])

    def test_store_socket_results_count_darwin_errors_but_discard_arguments(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(
                b"[5] connectx(0x6, 0xabcdf, 0, 0x4) = errno 0x24\n"
                b"[6] connect_nocancel(0x1, 0x234, 0x1c, 0) = errno 0x33\n"
                b"[7] connect(0, 0, 0, 0) = errno 0x33\n"
                b"[7] connectx(0x1, 0x2, 0, 0) = 0\n"
                b"[8] sendmsg_x(0xf, 0x88, 0x1, 0) = errno 0x2d\n"
                b"[9] setsockopt(0x4, 0, 0x1, 0xf) = errno 0x13\n"
                b"[8] socket(0x2, 0x1, 0, 0) = 0x3\n"
                b"[6] recvmsg(0x5, 0x2, 0, 0) = errno 0x23\n"
                b"[7] connect(0, 0, 0, 0) = errno 0x33 private\n"
                b"[pid 40 fd 2] [7] connect(0, 0, 0, 0) = errno 0x33\n"
                b"[8] connect(private, 0, 0, 0) = errno 0x33\n"
                b"[8] other(0, 0, 0, 0) = errno 0x33\n")
            self.assertEqual(session["store_error_signals"](path),
                             [("connect ENETUNREACH", 2), ("connectx pending", 1), ("connectx returned", 1),
                              ("sendmsg_x ENOTSUP", 1), ("setsockopt ENODEV", 1), ("stderr records", 1)])

    def test_filtered_network_results_report_only_counters_and_known_clients(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(
                b"[net 1] socket error 0\n[net 2] socket error 54\n[net 4] socket error 252\n"
                b"[net 1] tcp close tx1 rx2\n[net 3] tcp query tx0 rx1\n"
                b"[net 0] socket error 54\n[net 10] socket error 0\n[net 11] tcp close tx1 rx2\n"
                b"[net 1] tcp query tx2 rx3\n[net 2] tcp close tx1 rx2 private\n"
                b"payload [net 1] tcp close tx1 rx2\n[net 3] socket error 54@private.example\n"
                b"[net 1] tcp close tx2 rx2")
            self.assertEqual(session["store_error_signals"](path),
                             [("AppStore SO_ERROR clear", 1), ("AppStore TCP close tx 2-8191 rx 8192+", 1),
                              ("amsaccountsd TCP query tx 0-1 rx 2-8191", 1), ("appstored SO_ERROR ECONNRESET", 1),
                              ("itunesstored SO_ERROR other", 1)])

    def test_product_session_only_discloses_fixed_profile_and_dns_groups(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(
                b"[profile 1] sysctl model 0\n[profile 3] sysctl memory 12\n"
                b"[profile 9] match network 0\n[profile 1] property model 1\n"
                b"[profile 1] match agx 0\n[profile 1] path resources 1\n"
                b"[profile 1] path resource-child 0\n[profile 1] path diagnostics 1\n"
                b"[profile 2] path input 0\n[profile 2] path diagnostics.private 0\n"
                b"[profile 1] copy-from platform 1\n[profile 5] copy-to chosen 1\n"
                b"[profile 1] copy-from platform.private 1\n[profile 3] copy-to /private 0\n"
                b"[profile 1] match agx/private 0\n[profile 1] path resources/private 1\n"
                b"[profile 7] property other 0 on chosen\n[profile 7] bytes model 1 on platform\n"
                b"[profile 1] target security 0\n[profile 7] target diagnostics 1\n"
                b"[profile 8] target security.example 1\n[profile 1] target /private 0\n"
                b"[profile 7] property other 0 on chosen/private\n[profile 2] bytes private 0 on model\n"
                b"[profile 1] path model 1 on chosen\n[profile 9] property other 0 on network extra\n"
                b"[profile 5] path other 0\n[profile 8] sysctl cpu 2\n"
                b"[profile 1] sysctl cluster1 2\n[profile 7] path chosen 1\n[profile 8] path relative 0\n"
                b"[profile 1] sysctl cluster2 2\n[profile 7] path chosen/private 1\n"
                b"[net 5] tcp query tx1 rx2 group i\n[net 1] tcp close tx1 rx1 group *\n"
                b"[net 2] tcp query tx1 rx1 group ?\n[net 1] tcp close tx1 rx1 group k\n"
                b"[net 1] tcp query tx1 rx2 group a.private.example\n"
                b"[profile 5] sysctl hw.private 2\n[profile 0] sysctl model 0\n"
                b"[profile 9] property other 0 secret\n[profile 1] match storage 3\n"
                b"[profile 1] sysctl model 0")
            self.assertEqual(dict(session["store_error_signals"](path)), {
                "AppStore sysctl model ok": 1, "amsaccountsd sysctl memory short": 1,
                "jetpackassetd registry match network absent": 1, "AppStore registry property model present": 1,
                "AppStore registry match agx absent": 1, "AppStore registry path resources present": 1,
                "AppStore registry path resource-child absent": 1, "AppStore registry path diagnostics present": 1,
                "appstored registry path input absent": 1,
                "AppStore registry copy-from platform present": 1, "nsurlsessiond registry copy-to chosen present": 1,
                "akd registry property other absent on chosen": 1, "akd registry bytes model present on platform": 1,
                "AppStore registry target security absent": 1, "akd registry target diagnostics present": 1,
                "nsurlsessiond registry path other absent": 1, "appleaccountd sysctl cpu absent": 1,
                "AppStore sysctl cluster1 absent": 1, "akd registry path chosen present": 1,
                "appleaccountd registry path relative absent": 1,
                "nsurlsessiond TCP query tx 2-8191 rx 8192+ DNS match itunes subdomain": 1,
                "AppStore TCP close tx 2-8191 rx 2-8191 DNS match shared": 1,
                "appstored TCP query tx 2-8191 rx 2-8191 DNS match unmatched": 1})

    def test_store_only_identifies_known_unsupported_network_calls(self):
        result = session["iphone_services"].socket_result
        self.assertEqual(result(b"[9] necp_client_action(0x5, 0xb, 0xfeef, 0x10) = errno 0x2d\n"),
                         "necp_client_action ENOTSUP COPY_ROUTE_STATISTICS")
        self.assertEqual(result(b"[9] necp_client_action(0x5, 0xf00d, 0xb, 0x10) = errno 0x2d\n"),
                         "necp_client_action ENOTSUP other")
        self.assertEqual(result(b"[9] setsockopt(0x5, 0xffff, 0x1136, 0xfeef) = errno 0x2a\n"),
                         "setsockopt ENOPROTOOPT SO_MAX_PACING_RATE")
        self.assertEqual(result(b"[9] setsockopt(0x5, 0x6, 0x21b, 0xfeef) = errno 0x2a\n"),
                         "setsockopt ENOPROTOOPT TCP_ENABLE_L4S")
        self.assertEqual(result(b"[9] getsockopt(0x5, 0x6, 0x1136, 0xfeef) = errno 0x2a\n"),
                         "getsockopt ENOPROTOOPT TCP_other")
        self.assertIsNone(result(b"[9] setsockopt(0x5, 0xffff, 0x1136, 0xfeef) = errno 0x2a private\n"))

    def test_store_unsupported_calls_use_only_the_generated_abi_names(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(
                b"[8] kevent_id(0xf, 0x88, 0x1, 0) = errno 0x2d\n"
                b"[9] fcntl_nocancel(0x4, 0, 0x1, 0xf) = errno 0x13\n"
                b"[11] private(0x6, 0x41, 0x1, 0xf) = errno 0x4e\n"
                b"[6] kevent_id(0, 0, 0, 0) = errno 0x2d secret\n"
                b"[pid 49 fd 2] [6] ioctl(0x8, 0, 0, 0) = errno 0x4e\n"
                b"[8] open(0x8, 0, 0, 0) = errno 0x2\n"
                b"[9] getattrlistbulk(0x6, 0x234, 0x123, 0) = errno 0x4e\n"
                b"[10] sysctl(0x8, 0, 0, 0) = errno 0x16\n"
                b"[11] fsctl(0x8, 0, 0, 0) = errno 0x66\n")
            self.assertEqual(session["store_error_signals"](path),
                             [("fcntl ENODEV", 1), ("fsctl EOPNOTSUPP", 1),
                              ("getattrlistbulk ENOSYS", 1), ("kevent_id ENOTSUP", 1),
                              ("stderr records", 1), ("sysctl EINVAL", 1)])

    def test_process_query_failures_name_only_known_operation_and_flavor_pairs(self):
        result = session["iphone_services"].abi_failure
        self.assertEqual(result(b"[9] proc_info(0x2, 0xdad, 0x1c, 0xabcd) = errno 0x2d\n"),
                         "proc_info ENOTSUP PIDINFO LISTTHREADIDS")
        self.assertEqual(result(b"[7] proc_info_extended_id(0x3, 0, 0x9, 0xf) = errno 0x16\n"),
                         "proc_info_extended_id EINVAL PIDFDINFO KQUEUE_EXTINFO")
        self.assertEqual(result(b"[9] proc_info(0x3, 0xdad, 0x1c, 0xabcd) = errno 0x2d\n"),
                         "proc_info ENOTSUP PIDFDINFO other")
        self.assertEqual(result(b"[9] proc_info(0xa, 0, 0x3, 0xabcd) = errno 0x16\n"),
                         "proc_info EINVAL PIDORIGINATORINFO PID_UUID")
        self.assertEqual(result(b"[9] proc_info(0xa, 0, 0xdad, 0xabcd) = errno 0x2d\n"),
                         "proc_info ENOTSUP PIDORIGINATORINFO other")
        self.assertEqual(result(b"[9] proc_info(0xabc, 0xdad, 0x1c, 0xabcd) = errno 0x2d\n"),
                         "proc_info ENOTSUP other")
        self.assertIsNone(result(b"[9] proc_info(0x2, 0xdad, 0x1c, 0xabcd) = errno 0x2d private\n"))

    def test_store_media_error_subjects_exclude_dynamic_values(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(
                b"Bag lookup failed AMSErrorDomain Code=1 private@example.invalid Storefront\n"
                b"AMSErrorDomain Code=11, NSURLRequest failed HTTP status code: 503 private\n"
                b"AMSErrorDomain Code=12 private@example.invalid\n"
                b"AMSErrorDomain Code=314, bag Bag configuration name=secret\n"
                b"AMSErrorDomain Code=11010 account\n"
                b"AMSErrorDomain Code=17 storefront\n"
                b"[pid 90 fd 1] AMSErrorDomain Code=11, Bag response\n")
            self.assertEqual(session["store_error_signals"](path),
                             [("AMS 1 mentions bag", 1), ("AMS 1 mentions storefront", 1),
                              ("AMS 11 mentions HTTP 5xx", 1), ("AMS 11 mentions request", 1),
                              ("AMS 314 mentions bag", 1), ("AMS 314 mentions configuration", 1),
                              ("AMSErrorDomain", 6), ("AMSErrorDomain 1", 1), ("AMSErrorDomain 11", 1),
                              ("AMSErrorDomain 12", 1), ("AMSErrorDomain 17", 1), ("AMSErrorDomain 314", 1)])

    def test_store_hardware_and_region_error_phrases_are_distinct_from_transport(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(
                b"AMSErrorDomain Code=12 Mescal Failed Failed to fetch hardware info hidden@example.invalid\n"
                b"AMSFailureReason=Failed to fetch hardware info device=private\n"
                b"AMSErrorDomain Code=314, device not supported private\n"
                b"AMSErrorDomain Code=1 invalid country hidden@example.invalid\n"
                b"[pid 90 fd 1] AMSErrorDomain Code=12 Failed to fetch hardware info\n"
                b"AMSErrorDomain Code=12 Failed to fetch hardware info")
            self.assertEqual(dict(session["store_error_signals"](path)), {
                "AMS 12 mentions failed to fetch hardware info": 1,
                "AMS 12 mentions mescal failed": 1, "mescal failed": 1,
                "AMS 314 mentions device not supported": 1,
                "AMS 1 mentions invalid country": 1, "AMSErrorDomain": 3,
                "AMSErrorDomain 12": 1, "AMSErrorDomain 314": 1, "AMSErrorDomain 1": 1,
                "device not supported": 1, "failed to fetch": 2,
                "failed to fetch hardware info": 2, "invalid country": 1})

    def test_network_cancellations_are_separate_from_unavailable_hosts(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "events"
            path.write_bytes(b"Error Domain=NSURLErrorDomain Code=-999 private\n"
                             b"(NSURLErrorDomain error -1004.) no message\n"
                             b"kCFErrorDomainCFNetwork Code=-1003\n"
                             b"NSURLErrorDomain error -99999 ignored\n")
            self.assertEqual(session["store_error_signals"](path),
                             [("NSURLErrorDomain", 3), ("host not found", 1), ("host unreachable", 1),
                              ("request cancelled", 1)])

    def test_completed_dns_categories_separate_store_and_helper_and_reject_bad_input(self):
        read = session["store_dns"]
        with tempfile.TemporaryDirectory() as tmp:
            result = Path(tmp) / "session-dns"
            self.assertEqual(read(result), "unavailable")
            result.write_bytes(b"Ic4PlbIc4Sa-?x6")
            self.assertEqual(read(result), [("AppStore apps subdomain IPv4", 2),
                                            ("appstored account no answers", 1),
                                            ("helper itunes dual", 1), ("unknown client other IPv6", 1)])
            result.write_bytes(b"Fr4Fm4")
            self.assertEqual(read(result), [("AppFinder assets IPv4", 1), ("AppFinder charts IPv4", 1)])
            link = result.with_suffix(".link")
            link.symlink_to(result)
            self.assertEqual(read(link), "unavailable")
            for invalid in (b"Ic", b"Ic4" * 4097, b"Id+", b"Uc4", b"IA4", b"private-data"):
                result.write_bytes(invalid)
                self.assertEqual(read(result), "invalid data")

    def test_store_lookup_counts_exclude_unrelated_apps_and_unknown_names(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work) / "private/var/log"
            folder.mkdir(parents=True)
            log = folder / "launchd.log"
            log.write_bytes(b"failed lookup: name = com.apple.xpc.amsaccountsd, requestor = AppStore[70]\n"
                            b"failed lookup: name = com.apple.private, requestor = appstored[92]\n"
                            b"failed lookup: name = com.apple.apsd, requestor = Unrelated[7]\n")
            self.assertEqual(session["store_service_lookups"](Path(work)),
                             [("amsaccountsd", 1), ("files", 1), ("other", 1)])

    def test_service_intervals_count_only_new_complete_lines_for_known_clients(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root / "private/var/log"
            folder.mkdir(parents=True)
            log = folder / "launchd.log"
            activity = session["iphone_services"].ServiceActivity(root)
            def sample():
                return activity.sample(session["event_lines"], {"AppStore", "akd", "name-not-in-allowlist"})
            a = b"failed lookup: name = com.apple.xpc.amsaccountsd, requestor = AppStore[70]\n"
            b = b"failed lookup: name = com.apple.hidden, requestor = Preferences[48]\n"
            log.write_bytes(a + b"other\n" + b"partial ")
            self.assertEqual(sample(), (["AppStore", "akd"], [("AppStore to amsaccountsd", 1), ("files", 1)]))
            with log.open("ab") as out:
                out.write(a + b + b + a.replace(b"AppStore", b"unknown"))
            self.assertEqual(sample()[1], [("Preferences to other", 2), ("files", 1)])
            self.assertEqual(sample()[1], [("files", 1)])
            log.write_bytes(a)
            self.assertEqual(sample()[1], [("AppStore to amsaccountsd", 1), ("files", 1), ("truncated", 1)])
            log.rename(folder / "previous")
            log.write_bytes(b)
            self.assertEqual(sample()[1], [("Preferences to other", 1), ("files", 1)])
            log.unlink()
            log.symlink_to(folder / "previous")
            self.assertEqual(sample()[1], [])

    def test_service_job_may_have_an_unrelated_label_and_a_known_executable(self):
        classify = session["iphone_services"].job_category
        job = {"Label": "com.apple.opaque", "ProgramArguments": ["/usr/libexec/runningboardd", "secret"]}
        self.assertEqual(classify(job), "runningboardd")
        self.assertEqual(classify(dict(job, Program="/usr/libexec/containermanagerd")), "containermanagerd")
        self.assertEqual(classify(dict(job, Label="com.apple.amsaccountsd")), "amsaccountsd")
        for bad in ("", "/private/accountsd@example.invalid", "unknown", b"akd", 12):
            self.assertEqual(classify(dict(job, Program=bad)), "other")
        for args in (None, [1], [], "amsaccountsd", ["unknown", "AppStore"]):
            self.assertEqual(classify(dict(job, ProgramArguments=args)), "other")

    def test_failed_lookup_uses_the_job_for_an_alias_and_never_logs_the_name(self):
        services = session["iphone_services"]
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            jobs = root / "System/Library/xpc"
            jobs.mkdir(parents=True)
            def fixture(**items):
                return plistlib.dumps({"LaunchDaemons": {
                    name: {"Label": "com.apple." + name, "MachServices": {"com.apple." + endpoint: True}}
                    for name, endpoint in items.items()}}, fmt=plistlib.FMT_BINARY)
            (jobs / "launchd.plist.orig").write_bytes(fixture(imagent="hidden", unknown="private", akd="live"))
            (jobs / "launchd.plist").write_bytes(fixture(akd="live"))
            folder = root / "private/var/log"
            folder.mkdir(parents=True)
            (folder / "launchd.log").write_bytes(
                b"failed lookup: name = com.apple.hidden, requestor = appstored[42]\n"
                b"failed lookup: name = com.apple.private, requestor = StoreKitUIService[4]\n"
                b"failed lookup: name = com.apple.live, requestor = Preferences[61]\n"
                b"failed lookup: name = com.apple.private, requestor = CamRunner[77]\n")
            events = root / "events"
            events.write_bytes(b"NSCocoaErrorDomain Code=4099 com.apple.hidden com.apple.hidden.\n"
                               b"NSCocoaErrorDomain Code=4099 secret payload\n"
                               b"NSCocoaErrorDomain Code=4097 com.apple.live NSPOSIXErrorDomain Code=19}\n"
                               b"AMSErrorDomain Code=12, AMSErrorDomain Code=12 com.apple.private\n"
                               b"AMSErrorDomain Code=314 com.apple.hidden com.apple.live\n"
                               b"AMSErrorDomain Code=11@example.invalid com.apple.hidden\n"
                               b"NSCocoaErrorDomain Code=40999 com.apple.hidden\n"
                               b"ikernel:   writev fd 1: NSCocoaErrorDomain Code=4097 com.apple.hidden\n"
                               b"private com.apple.live no error\n")
            self.assertEqual(session["store_service_lookups"](root, events),
                             [("4097 mentions akd registered", 1), ("4099 mentions imagent omitted", 1),
                              ("4099 mentions unspecified", 1), ("AMS 12 mentions other omitted", 1),
                              ("AMS 314 mentions akd registered", 1), ("AMS 314 mentions imagent omitted", 1),
                              ("POSIX 19 mentions akd registered", 1),
                              ("files", 1), ("imagent omitted", 1), ("other omitted", 1)])
            self.assertEqual(services.failed_lookups(root, session["event_lines"], clients="account"),
                             [("akd registered", 1), ("files", 1)])
            self.assertEqual(services.failed_lookups(root, session["event_lines"], clients="camera"),
                             [("files", 1), ("other omitted", 1)])
            (jobs / "launchd.plist").write_bytes(b"unreadable")
            self.assertEqual(session["store_service_lookups"](root), [("files", 1), ("other", 2)])

    def test_account_shortcut_after_two_stable_offline_readings_only(self):
        check = session["confirmed_store_error"]
        tabs = category("today")[1][:5]
        error = [box("cannot", 263, 600), box("connect", 342, 600), box("retry", 365, 799)]
        failed = page(error + tabs)
        self.read.side_effect = [failed, failed]
        self.assertTrue(check(self.frames, self.active, self.read))
        for word in ("install", "account", "get", "agree", "cancel", "password", "code", "allow"):
            self.read.side_effect = [failed, page(tabs + error + [box(word, 50, 60)])]
            self.assertFalse(check(self.frames, self.active, self.read))
        def update(*args):
            self.frames.last = (*self.frame[:2], 2, self.frame[3])
            return failed
        self.read.side_effect = update
        self.assertFalse(check(self.frames, self.active, self.read))
        self.frames.closed = True
        self.assertFalse(check(self.frames, self.active, self.read))

    def test_opt_out_confirmation_reads_whole_line_and_never_uses_the_turn_on_label(self):
        choose = session["personalization_choice"]
        frame = (800, 1600, 0, b"\xff" * (800 * 1600 * 4))
        prompt = [box(t, 120, 250) for t in "personalized ads app store".split()]
        off = [box(t, 170 + 115*i, 1360, 110, 35) for i, t in enumerate("turn off personalized ads".split())]
        noisy = [(*b[:5], 54) for b in off]
        first = choose(*page(prompt + off), frame, "11")
        self.assertIsNotNone(first)
        line = [(s, x, y - 1336, w, h, c) for s, x, y, w, h, c in off]
        for label, valid in ((line, True), (line + [box("later", 699, 32)], False),
                             ([line[0], ("on", *line[1][1:]), *line[2:]], False), (line[:-1], False)):
            def read(action, w, h, gray, mode):
                self.assertEqual(w * h, len(gray))
                return (), label if mode == "7" else []
            with mock.patch.dict(choose.__globals__, recognize=read):
                actual = choose(*page(prompt + noisy), frame, "6", first)
                self.assertEqual(actual, first if valid else None)
                self.assertIsNone(choose(*page(prompt + noisy), frame, "6"))
                self.assertIsNone(choose(*page(prompt + noisy + [box("payment", 10, 824)]), frame, "6", first))

    def test_partial_store_controls_are_diagnostic_only(self):
        footer = session["feature_footer"]
        self.assertEqual(list(footer(self.frame)), [])
        width, height = 360, 800
        white = b"\xff" * 4
        pill = white * 124 + b"\x00\x72\xfa\xff" * 112 + white * 124
        image = white * width * 708 + pill * 46 + white * width * 46
        read = mock.Mock(side_effect=[((), [("private@example.com",), ("settings",)]),
                                      (("continue-text",), [("continue",)])])
        with mock.patch.dict(footer.__globals__, recognize=read), mock.patch.object(session["panel"], "touch") as tap:
            self.assertEqual(list(footer((width, height, 0, image))), [
                ("lower", "no-blue", "brief", "settings"), ("bottom", "solid-blue", "brief", "continue")])
            tap.assert_not_called()

    def test_wider_layout_only_for_unresolved_introduction_before_get(self):
        check = session["wide_intro_check"]
        intro = page([box(label, 65, 55 + i * 97) for i, label in enumerate(
            "what's new on the app store changes for games apps and search notifications purchases".split())])
        self.frames.last = (800, 1600, 0, b"\xff" * (800 * 1600 * 4))
        read = mock.Mock(return_value=intro)
        fg = mock.Mock(return_value=True)
        missing = ["category browsing", "TestFlight Get", "TestFlight registration", "TestFlight launch"]
        with mock.patch.dict(check.__globals__, read_panel=read, foreground=fg):
            self.assertTrue(check(missing, None, self.frames))
            self.assertEqual([call.args[2] for call in read.call_args_list], ["11", "6"])
            for result in (missing[1:], missing[:1] + missing[2:], [], ["TestFlight launch"]):
                self.assertFalse(check(result, None, self.frames))
            for label in ("sign in", "continue", "agree", "error", "payment", "turn on", "privacy"):
                changed = page(intro[1] + [box(word, 33, 1400) for word in label.split()])
                read.side_effect = [intro, changed]
                self.assertFalse(check(missing, None, self.frames), label)
            self.frames.closed = True
            self.assertFalse(check(missing, None, self.frames))

    @mock.patch("time.sleep")
    def test_canonical_product_link_must_leave_the_store_and_reopen_it(self, _):
        compare = session["testflight_https"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1")
        with tempfile.TemporaryDirectory() as work, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(session["panel"], "touch") as touch:
            kernel = Path(work) / "ikernel"
            folder = kernel.parent / "root/private/var/idroid"
            folder.mkdir(parents=True)
            marker = folder / "session-https-testflight"
            def home(*args):
                nonlocal front
                front = after_home
            def consume(proc, timeout, opened):
                nonlocal front
                self.assertEqual(marker.read_bytes(), b"")
                self.assertFalse(opened())
                marker.unlink()
                front = destination
                self.assertFalse(opened())
                self.frames.count += 1
                return opened()
            with mock.patch.dict(compare.__globals__, home_button=home, wait_for=consume,
                                 foreground=lambda kernel, target: front == target):
                args = (None, kernel, None, self.frames, lambda: front == b"I")
                for after_home, destination, expected in (
                        (b"-", b"I", True), (b"I", b"I", False), (b"-", b"U", False),
                        (b"-", b"P", False), (b"P", b"I", False)):
                    front = b"I"
                    self.assertEqual(compare(*args), expected)
                    self.assertFalse(marker.exists())
                for key in env:
                    front = b"I"
                    with mock.patch.dict(os.environ, {key: "0"}):
                        self.assertFalse(compare(*args))
                        self.assertEqual(front, b"I")
                touch.assert_not_called()

    def test_region_neutral_and_https_links_share_one_get_check(self):
        verify = session["verify_store"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   IDROID_VERIFY_STORE="1", IDROID_STORE_COMPOSITOR="1")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True):
            for offline, native, attempts in ((False, True, 1), (True, False, 0), (True, True, 1)):
                compare = mock.Mock(return_value=native)
                with mock.patch.dict(verify.__globals__, store_first_run=lambda *_: True,
                                     foreground=lambda *_: False, confirmed_store_error=lambda *_: offline,
                                     testflight_https=compare, launch=lambda *_: True, home_button=mock.Mock()), \
                        mock.patch.object(store, "browse", return_value=False), \
                        mock.patch.object(store, "request_get", return_value=False) as get:
                    missing = verify(None, Path(tmp) / "ikernel", None, self.frames, "++-+++++")
                self.assertEqual(len(missing), 4)
                self.assertEqual(compare.call_count, int(offline))
                self.assertEqual(get.call_count, attempts)

    def test_product_link_gets_a_fresh_transition_only_from_a_confirmed_intro(self):
        verify = session["verify_store"]
        with tempfile.TemporaryDirectory() as work, mock.patch.dict(os.environ, {
                "GITHUB_EVENT_NAME": "workflow_dispatch", "IDROID_TARGET": "local",
                "IDROID_VERIFY_STORE": "1"}, clear=True):
            kernel = Path(work) / "ikernel"
            for success, intro in ((True, False), (False, False), (False, True)):
                events = []
                def home(*args):
                    events.append("home")
                def launch(*args):
                    events.append(args[-1])
                    return False
                with mock.patch.dict(verify.__globals__, home_button=home, launch=launch,
                        foreground=lambda *_: True, processes=lambda *_: {"AppStore"},
                        confirmed_feature_list=lambda *_: intro), \
                        mock.patch.object(store, "browse", return_value=success), \
                        mock.patch.object(store, "request_get") as get:
                    missing = verify(None, kernel, None, self.frames, "++-+++++")
                    self.assertEqual(events, ["home", b"T"] if intro else [b"T"])
                    self.assertIn("TestFlight Get", missing)
                    get.assert_not_called()

    def test_store_transfer_files_require_consumption_and_independent_exact_reports(self):
        run = session["store_transfers"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_STORE_AFTER_STOREKIT="1", IDROID_STORE_TRANSFER="1")
        foreground, wait_for = mock.Mock(return_value=True), mock.Mock()
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.dict(run.__globals__, foreground=foreground, wait_for=wait_for,
                                processes=lambda *_: {"DevRunner"}):
            kernel = Path(tmp) / "ikernel"
            doc = kernel.parent / "root/private/var/mobile/Containers/Data/Application/app/Documents"
            doc.mkdir(parents=True)
            (doc / "DevProbe-view").write_bytes(b"+")
            marker = doc / "DevProbe-transfer-request"
            front = doc / "DevProbe-transfer-foreground"
            back = doc / "DevProbe-transfer-background"
            args = (None, kernel, self.frames)
            for key in env:
                with mock.patch.dict(os.environ, {key: ""}), self.assertRaises(RuntimeError):
                    run(*args)
            with mock.patch.dict(os.environ, IDROID_STORE_OVERLAY="1"), self.assertRaises(RuntimeError):
                run(*args)
            foreground.return_value = False
            with self.assertRaises(RuntimeError):
                run(*args)
            foreground.return_value = True
            wait_for.assert_not_called()
            front.symlink_to(doc / "missing")
            with self.assertRaisesRegex(RuntimeError, "fresh"):
                run(*args)
            front.unlink()
            consume = False

            def report(proc, timeout, ready):
                self.assertTrue(marker.is_file())
                self.assertFalse(ready())
                if consume:
                    marker.unlink()
                front.write_bytes(b"+++++----------")
                self.assertFalse(ready())
                back.write_bytes(b"------------+--")
                self.assertTrue(ready())
                return True
            wait_for.side_effect = report
            with contextlib.redirect_stdout(io.StringIO()) as first:
                run(*args)
            self.assertNotIn("verified", first.getvalue())
            self.assertFalse(marker.exists())
            with self.assertRaisesRegex(RuntimeError, "fresh"):
                run(*args)
            front.unlink()
            back.unlink()
            consume = True
            with contextlib.redirect_stdout(io.StringIO()) as second:
                run(*args)
            self.assertIn("foreground verified file", second.getvalue())
            self.assertIn("background incomplete background interrupted", second.getvalue())
            self.assertNotIn("Store result", second.getvalue())

    def test_public_transfer_verification_requires_file_record_and_completion(self):
        summary = session["transfer_summary"]
        self.assertEqual(summary("-++++----------"), "verified file")
        for i in range(1, 15):
            flags = list("+++++----------")
            flags[i] = "-" if flags[i] == "+" else "+"
            self.assertNotIn("verified", summary("".join(flags)))
        for invalid in ("private.example", "+++++", "?" * 15, "+++++----------x"):
            self.assertEqual(summary(invalid), "unconfirmed")

    def test_settings_before_store_requires_signed_out_form_and_home(self):
        check = session["settings_before_store"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_STORE_PRODUCT="1", IDROID_STORE_SETTINGS="1")
        launch, home = mock.Mock(return_value=True), mock.Mock()
        screen = mock.Mock(return_value=(("account", "identifier-form"), []))
        args = (None, Path("ikernel"), None, self.frames)
        with mock.patch.dict(os.environ, env, clear=True), mock.patch.dict(
                check.__globals__, launch=launch, home_button=home, read_panel=screen,
                foreground=lambda *_: True, processes=lambda *_: set()):
            for key in env:
                with mock.patch.dict(os.environ, {key: ""}), self.assertRaises(RuntimeError):
                    check(*args)
            for app in ("Preferences", "AppStore"):
                with mock.patch.dict(check.__globals__, processes=lambda *_: {app}), self.assertRaises(RuntimeError):
                    check(*args)
            launch.assert_not_called()
            screen.side_effect = [(("identifier-form",), []), (("sign-in-error",), [])]
            with self.assertRaisesRegex(RuntimeError, "identifier"):
                check(*args)
            home.assert_not_called()
            screen.side_effect = None
            with mock.patch.dict(check.__globals__, foreground=mock.Mock(side_effect=[True, True, False])), \
                    self.assertRaisesRegex(RuntimeError, "Home"):
                check(*args)
            check(*args)
            launch.assert_called_with(*args, "Preferences", b"P")
            home.assert_called_with(*args[:3], 20)

    def test_storekit_first_requires_a_fresh_query_and_return_to_home(self):
        query = session["storekit_first"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_STORE_AFTER_STOREKIT="1")
        stage, home, front, developer = mock.Mock(), mock.Mock(), mock.Mock(), mock.Mock()
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.dict(query.__globals__, stage_probe=stage, developer_session=developer,
                                home_button=home, foreground=front, processes=lambda *_: set()):
            kernel = Path(tmp) / "ikernel"
            args = (None, kernel, None, self.frames)
            for key in env:
                with mock.patch.dict(os.environ, {key: ""}), self.assertRaises(RuntimeError):
                    query(*args)
            with mock.patch.dict(query.__globals__, processes=lambda *_: {"AppStore"}), self.assertRaises(RuntimeError):
                query(*args)
            stage.assert_not_called()
            with self.assertRaisesRegex(RuntimeError, "initial storefront"):
                query(*args)
            home.assert_not_called()
            doc = kernel.parent / "root/private/var/mobile/Containers/Data/Application/app/Documents"
            doc.mkdir(parents=True)

            def supply(*args):
                (doc / "DevProbe-view").write_bytes(b"+")
                (doc / "DevProbe-storefront").write_bytes(b"-+++")
            developer.side_effect = supply
            front.side_effect = [True, False]
            with self.assertRaisesRegex(RuntimeError, "lost Home"):
                query(*args)
            with self.assertRaisesRegex(RuntimeError, "fresh apps"):
                query(*args)
            (doc / "DevProbe-view").unlink()
            with self.assertRaisesRegex(RuntimeError, "fresh apps"):
                query(*args)
            (doc / "DevProbe-storefront").unlink()
            front.side_effect = [True, True]
            query(*args)
            self.assertEqual(front.call_args_list[-2:], [mock.call(kernel, b"D"), mock.call(kernel, b"-")])
            stage.assert_called_with(Path(tmp), "DevProbe.ipa")
            home.assert_called_with(*args[:3])
            for path in doc.glob("DevProbe-*"):
                path.unlink()
            front.side_effect = [True, True]
            with mock.patch.dict(os.environ, IDROID_STORE_OVERLAY="1", IDROID_STORE_SHEET="1"), \
                    mock.patch.dict(query.__globals__, store_recommendation=mock.Mock(),
                                    same_process_store_sheet=mock.Mock()) as context:
                query(*args)
                context["store_recommendation"].assert_called_once_with(None, kernel, self.frames)
                context["same_process_store_sheet"].assert_not_called()
            home.assert_called_with(*args[:3], 20)
            for path in doc.glob("DevProbe-*"):
                path.unlink()
            front.side_effect = [True, True]
            with mock.patch.dict(os.environ, IDROID_STORE_SHEET="1"), \
                    mock.patch.dict(query.__globals__, same_process_store_sheet=mock.Mock()) as context:
                query(*args)
                context["same_process_store_sheet"].assert_called_once_with(None, kernel, self.frames,
                                                                            before_store=True)
            home.assert_called_with(*args[:3], 20)

    def test_product_welcome_only_reports_known_terms_in_both_reads(self):
        observe = session["observe_store_sheet"]
        intro = [box(t, 50, 86) for t in "welcome to the appstore private-text purchases continue".split()]
        other = [box(t, 50, 86) for t in "welcome app store private-text continue".split()]
        self.read.side_effect = [page(intro), page(other)]
        with mock.patch.dict(observe.__globals__, read_panel=self.read), \
                mock.patch.object(session["panel"], "touch") as touch:
            observe(self.frames, self.active)
            self.assertIn("welcome page app-store continue welcome", self.output.getvalue())
            self.assertNotIn("private-text", self.output.getvalue())
            self.assertNotIn("purchases", self.output.getvalue())
            self.assertNotIn("details visible", self.output.getvalue())
            touch.assert_not_called()

    def test_recommendation_needs_both_labels_on_the_same_card(self):
        visible = store.testflight_recommendation
        title, get = box("testflight", 200, 1350, 150), box("get", 637, 1371)
        self.assertTrue(visible(*page([title, get]), 800, 1600))
        for labels in ([title], [get], [self.title, get], [title, self.get], [title, get, get],
                       [title, box("get", 632, 1360, confidence=50)], [title, box("get", 615, 1186)],
                       [title, get, box("confirm", 61, 580)], [title, get, box("€1.99", 405, 1322)],
                       [title, get, box("reviews", 41, 90)], [title, get] + category("apps")[1]):
            self.assertFalse(visible(*page(labels), 800, 1600))

    def test_recommendation_is_observed_only_in_fresh_active_fixture_after_callback(self):
        observe = session["store_recommendation"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_STORE_AFTER_STOREKIT="1", IDROID_STORE_OVERLAY="1")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(session["panel"], "touch") as touch, mock.patch.object(store, "request_get") as get:
            kernel = Path(tmp) / "ikernel"
            docs = kernel.parent / "root/private/var/mobile/Containers/Data/Application/fixture/Documents"
            docs.mkdir(parents=True)
            (docs / "DevProbe-view").write_bytes(b"+")
            front = docs / "DevProbe-storefront"
            marker = docs / "DevProbe-show-overlay"
            outcome = docs / "DevProbe-overlay"
            def answer(proc, limit, condition):
                if limit == 45:
                    self.assertTrue(marker.exists())
                    self.assertFalse(condition())
                    marker.unlink()
                    outcome.write_bytes(response)
                    if changed:
                        self.frames.count += 1
                return condition()
            self.read.return_value = page([box("testflight", 200, 1350, 150), box("get", 637, 1371)])
            with mock.patch.dict(observe.__globals__, foreground=lambda k, code: code == b"D",
                                 processes=lambda *_: {"DevRunner"}, read_panel=self.read,
                                 wait_for=mock.Mock(side_effect=answer)) as context:
                for key in env:
                    with mock.patch.dict(os.environ, {key: "0"}), self.assertRaises(RuntimeError):
                        observe(None, kernel, self.frames)
                for sample in (b"---+", b"-++-", b"+++?", b"++++private"):
                    front.write_bytes(sample)
                    observe(None, kernel, self.frames)
                context["wait_for"].assert_not_called()
                front.write_bytes(b"-+++")
                presented = b"++" + b"-" * 14
                unsupported = b"+-+" + b"-" * 7 + b"+" + b"-" * 5
                for response, changed in ((presented + b"private", True), (b"+-+-----+", True),
                                          (unsupported, True), (presented, False), (presented, True)):
                    outcome.unlink(missing_ok=True)
                    observe(None, kernel, self.frames)
                    self.assertEqual(self.read.call_count, 2 if changed and response == presented else 0)
                    self.assertFalse(marker.exists())
                self.assertIn("TestFlight and Get visible verified", self.output.getvalue())
                self.assertIn("store-error unsupported-platform", self.output.getvalue())
                self.assertNotIn("private", self.output.getvalue())
                with self.assertRaisesRegex(RuntimeError, "fresh fixture"):
                    observe(None, kernel, self.frames)
                touch.assert_not_called()
                get.assert_not_called()

    def test_same_process_sheet_needs_a_current_storefront_and_new_presentation(self):
        compare = session["same_process_store_sheet"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_STORE_SHEET="1")
        observe = mock.Mock()
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(session["panel"], "touch") as touch, \
                mock.patch.object(store, "request_get") as get:
            kernel = Path(tmp) / "ikernel"
            args = None, kernel, self.frames
            docs = Path(tmp) / "root/private/var/mobile/Containers/Data/Application/fixture/Documents"
            docs.mkdir(parents=True)
            (docs / "DevProbe-view").write_bytes(b"+")
            front = docs / "DevProbe-storefront"
            marker = docs / "DevProbe-show-testflight"
            result = docs / "DevProbe-sheet"
            def answer(proc, limit, condition):
                if limit == 45:
                    self.assertTrue(marker.exists())
                    self.assertFalse(condition())
                    marker.unlink()
                    if response:
                        result.write_bytes(response)
                    if changed:
                        self.frames.count += 1
                return condition()
            with mock.patch.dict(compare.__globals__, foreground=lambda k, code: code == b"D",
                                 processes=lambda *_: {"DevRunner"}, observe_store_sheet=observe,
                                 wait_for=mock.Mock(side_effect=answer)) as context:
                front.write_bytes(b"-+++")
                compare(*args, before_store=True)
                for key in env:
                    with mock.patch.dict(os.environ, {key: "0"}):
                        compare(*args)
                with mock.patch.dict(os.environ, IDROID_STORE_AFTER_STOREKIT="1"):
                    compare(*args)
                    for key in ("IDROID_STORE_TRANSFER", "IDROID_STORE_OVERLAY"):
                        with mock.patch.dict(os.environ, {key: "1"}):
                            compare(*args, before_store=True)
                    with mock.patch.dict(compare.__globals__, processes=lambda *_: {"DevRunner", "AppStore"}):
                        compare(*args, before_store=True)
                for data in (b"---+", b"+++-", b"+?++", b"++++private"):
                    front.write_bytes(data)
                    compare(*args)
                context["wait_for"].assert_not_called()
                front.write_bytes(b"-+++")
                for response, changed in ((b"", True), (b"++-", True), (b"+++private", True),
                                          (b"+++", False), (b"+++", True)):
                    result.unlink(missing_ok=True)
                    compare(*args)
                    self.assertEqual(observe.call_count, int(changed and response == b"+++"))
                    self.assertFalse(marker.exists())
                with self.assertRaisesRegex(RuntimeError, "fresh fixture"):
                    compare(*args)
                result.unlink()
                with mock.patch.dict(os.environ, IDROID_STORE_AFTER_STOREKIT="1"):
                    compare(*args, before_store=True)
                    self.assertEqual(observe.call_count, 2)
                    self.assertFalse(marker.exists())
                    with self.assertRaisesRegex(RuntimeError, "fresh fixture"):
                        compare(*args, before_store=True)
                get.assert_not_called()
                touch.assert_not_called()

    @mock.patch("time.sleep")
    def test_storekit_comparison_only_observes_an_opted_in_fresh_product_controller(self, _):
        observe = session["store_sheet"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_VERIFY_STORE="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_STORE_SHEET="1")
        stage, sideload, developer = mock.Mock(), mock.Mock(), mock.Mock()
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.dict(observe.__globals__, stage_probe=stage, sideload=sideload, developer_session=developer,
                                store_observation=lambda *_: ("ok", "available", "loaded", True, "loaded"),
                                foreground=lambda *args: args[-1] == b"L", processes=lambda *_: {"Runner"},
                                read_panel=self.read), mock.patch.object(store, "request_get") as get, \
                mock.patch.object(session["panel"], "touch") as touch:
            kernel = Path(tmp) / "ikernel"
            args = (None, kernel, None, self.frames, Path(tmp) / "audio")
            for key in env:
                with mock.patch.dict(os.environ, {key: ""}), self.assertRaises(RuntimeError):
                    observe(*args)
            stage.assert_not_called()
            observe(*args)
            self.assertEqual(stage.call_args_list[:2], [mock.call(Path(tmp), "DevProbe.ipa"), mock.call(Path(tmp))])
            developer.assert_called_once_with(*args[:4], stage.return_value)
            self.assertIn("TestFlight details visible, Get position confirmed", self.output.getvalue())
            self.read.return_value = page(self.product + [box("password", 200, 150)])
            observe(*args)
            self.assertIn("TestFlight details unconfirmed", self.output.getvalue())
            self.read.return_value = page(self.product[:-2])
            observe(*args)
            self.assertEqual(self.output.getvalue().count("TestFlight details visible"), 1)
            document = Path(tmp) / "root/private/var/mobile/Containers/Data/Application/app/Documents"
            document.mkdir(parents=True)
            (document / "LaunchTrials.json").touch()
            with self.assertRaises(RuntimeError):
                observe(*args)
            (document / "LaunchTrials.json").rename(document / "DevProbe-view")
            with self.assertRaises(RuntimeError):
                observe(*args)
            self.assertEqual(sideload.call_count, 3)
            self.assertEqual(developer.call_count, 3)
            with mock.patch.dict(os.environ, IDROID_STORE_AFTER_STOREKIT="1"):
                with self.assertRaisesRegex(RuntimeError, "earlier StoreKit query"):
                    observe(*args)
                (document / "DevProbe-view").write_bytes(b"+")
                (document / "DevProbe-storefront").write_bytes(b"-+++")
                observe(*args)
            self.assertEqual(sideload.call_count, 4)
            self.assertEqual(developer.call_count, 3)
            get.assert_not_called()
            touch.assert_not_called()

    @mock.patch("time.sleep")
    def test_fixed_introduction_error_stops_earlier_without_authorizing_input(self, _):
        check = session["store_first_run"]
        title = [box(word, 52, 142) for word in "what's new on the app store".split()]
        labels = title + [box("could", 82, 710), box("not", 159, 710), box("continue", 300, 1332, 192)]
        self.read.return_value = page(labels)
        layout = ("high-confidence", "same-line", "body", "small", "could-not")
        with mock.patch.dict(check.__globals__, disposable_store=lambda: True, store_error_layout=lambda *_: layout), \
                mock.patch("time.monotonic", side_effect=[0, 5, 10, 15]):
            self.assertFalse(check(self.frames, self.active, self.read, self.tap))
            self.assertIn("unchanged introduction error", self.output.getvalue())
            self.assertEqual(self.read.call_count, 6)
            self.tap.assert_not_called()

    def test_stalled_introduction_probe_requires_a_matching_error_and_home(self):
        verify = session["verify_store"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local", IDROID_STORE_SHEET="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1", RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
        title = [box(word, 52, 142) for word in "what's new on the app store".split()]
        labels = title + [box("could", 82, 710), box("not", 159, 710), box("continue", 300, 1332, 192)]
        crop = ("high-confidence", "same-line", "body", "small", "could-not")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(session["panel"], "touch") as touch, \
                mock.patch.object(store, "request_get") as get:
            args = (None, Path(tmp) / "ikernel", None, self.frames, "++-+++++", Path(tmp) / "audio")
            for extra, layout, reached_home, enabled in (
                    ("", crop, True, True), ("", crop, False, True), ("", crop, True, False),
                    ("", ("ambiguous-phrase",), True, True), ("password", crop, True, True),
                    ("confirm", crop, True, True), ("sign in", crop, True, True),
                    ("privacy policy", crop, True, True), ("$2.99", crop, True, True)):
                front = b"I"
                def home(*args):
                    nonlocal front
                    if reached_home:
                        front = b"-"
                other = labels + [box(word, 111, 756) for word in extra.split()]
                read = mock.Mock(side_effect=[page(labels), page(labels), page(other)])
                observe = mock.Mock()
                with mock.patch.dict(verify.__globals__, store_first_run=lambda *_: False,
                                     store_sheet=observe, store_error_layout=lambda *_: layout, read_panel=read,
                                     foreground=lambda k, t: front == t, processes=lambda *_: {"AppStore"},
                                     home_button=home, feature_footer=lambda f: []), \
                        mock.patch.dict(os.environ, IDROID_STORE_SHEET="1" if enabled else "0"):
                    self.assertEqual(len(verify(*args)), 4)
                    eligible = enabled and not extra and layout == crop
                    self.assertEqual(observe.call_count, int(eligible and reached_home))
                    if not eligible:
                        self.assertEqual(front, b"I")
            get.assert_not_called()
            touch.assert_not_called()

    def test_comparison_is_separate_from_the_native_store_result(self):
        verify = session["verify_store"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local", IDROID_STORE_SHEET="1",
                   IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True):
            args = (None, Path(tmp) / "ikernel", None, self.frames, "++-+++++", Path(tmp) / "audio")
            for ready, offline in ((True, True), (False, False), (True, False)):
                observe = mock.Mock()
                with mock.patch.dict(verify.__globals__, store_first_run=lambda *_: ready,
                                     store_sheet=observe, launch=lambda *_: False,
                                     confirmed_store_error=lambda *_: offline,
                                     foreground=lambda *_: False), mock.patch.object(store, "browse", return_value=False):
                    missing = verify(*args)
                    self.assertEqual(4, len(missing))
                    self.assertEqual(observe.call_count, int(ready and offline))

    def test_no_implicit_install_and_no_action_on_sign_in(self):
        verify = session["verify_store"]
        with tempfile.TemporaryDirectory() as work:
            kernel = Path(work) / "ikernel"
            state = Path(work) / "root/private/var/idroid"
            state.mkdir(parents=True)
            with mock.patch.dict(os.environ, {"GITHUB_EVENT_NAME": "push", "IDROID_TARGET": "local",
                                              "IDROID_VERIFY_STORE": "1"}, clear=True):
                with self.assertRaises(RuntimeError):
                    verify(None, kernel, None, self.frames, "++-+++++")
                os.environ["GITHUB_EVENT_NAME"] = "workflow_dispatch"
                read = lambda *_: page([box(t, 20, 35) for t in ("private@example.com", "sign", "in")])
                command = mock.Mock()
                with mock.patch.dict(verify.__globals__, read_panel=read, command=command, launch=lambda *_: True,
                                     wait_for=lambda *_: False), mock.patch.object(store, "browse", return_value=True), \
                        mock.patch.object(store, "request_get", return_value=True) as get, \
                        mock.patch.object(session["panel"], "touch") as touch:
                    self.assertIn("TestFlight Get", verify(None, kernel, None, self.frames, "++++++++"))
                    get.assert_not_called()
                    missing = verify(None, kernel, None, self.frames, "++-+++++")
                    get.assert_called_once()
                    self.assertEqual(missing, ["TestFlight registration", "TestFlight launch"])
                    command.assert_not_called()
                    touch.assert_not_called()
                self.assertIn("sign-in", self.output.getvalue())
                self.assertNotIn("private@", self.output.getvalue())
                self.assertFalse(any(state.iterdir()))


if __name__ == "__main__":
    unittest.main()
