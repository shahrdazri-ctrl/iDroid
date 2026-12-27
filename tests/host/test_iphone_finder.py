# SPDX-License-Identifier: GPL-3.0-or-later
"""App Finder's ordinary list and details. No live requests, credentials or Apple UI."""
import contextlib
import io
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest import mock

with mock.patch.object(sys, "path", list(sys.path)):
    session = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/iphone-session.py"))
finder = session["iphone_finder"]


def label(text, x, y):
    return text, x, y, 88, 28, 94


def screen(boxes):
    return session["screen_flags"](b"A", " ".join(b[0] for b in boxes)), boxes


class FinderTest(unittest.TestCase):
    def setUp(self):
        self.frame = (800, 1600, 0, b"fixture")
        self.frames = mock.Mock(last=self.frame, count=1, closed=False)
        self.active = mock.Mock(return_value=True)
        self.tap = mock.Mock()
        self.header = [label("app", 38, 140), label("finder", 165, 140),
                       label("free", 143, 303), label("paid", 380, 303), label("search", 577, 303)]
        self.names = {"reader", "maps", "camera"}
        self.rows = [label(s, 233, 520 + i * 153) for i, s in enumerate(sorted(self.names))]
        self.chart = screen(self.header + self.rows)
        self.output = io.StringIO()
        ctx = contextlib.redirect_stdout(self.output)
        ctx.__enter__()
        self.addCleanup(ctx.__exit__, None, None, None)

    @mock.patch("time.sleep")
    def test_two_charts_and_quick_search_stop_before_any_product_action(self, _):
        def line(words, y):
            return [label(t, 77 + 90*i, y) for i, t in enumerate(words.split())]
        suggestions = screen(self.header + line("quick searches", 523) +
                             [label("testflight", 178, 648), label("garageband", 178, 757)])
        results = screen(self.header + [label("testflight", 90, 390), label("testflight", 218, 541),
                                       label("apple", 218, 578), label("free", 598, 557)])
        detail = screen(line("app details", 95) + line("testflight apple free", 333) +
                        line("open in app store", 460) + line("apple handles sign in", 637) +
                        line("version requires", 760))
        read = mock.Mock(side_effect=[r for s in (self.chart, self.chart, suggestions, results, detail)
                                      for r in (s, s)])
        self.tap.side_effect = lambda _: setattr(self.frames, "count", self.frames.count + 1)
        with mock.patch.object(finder, "chart_names", return_value=self.names):
            self.assertTrue(finder.browse(self.frames, self.active, read, self.tap))
        self.assertEqual([c.args[0] for c in self.tap.call_args_list],
                         [(424/800, 317/1600), (621/800, 317/1600),
                          (222/800, 662/1600), (262/800, 555/1600)])
        self.assertNotIn("reader", self.output.getvalue())

    @mock.patch("time.sleep")
    def test_only_the_open_row_of_the_verified_free_product_can_launch_the_store(self, _):
        def line(words, x, y):
            return [label(t, x + 110*i, y) for i, t in enumerate(words.split())]
        title = line("app details", 273, 120) + [
            label("testflight", 330, 230), label("apple", 320, 292), label("free", 296, 354)]
        row = line("open in app store", 177, 464)
        preview = line("preview with storekit", 267, 575)
        # The details below the buttons also mention the App Store.
        # Only the standalone action can ever become a tap location.
        detail = (line("app store", 410, 680) + line("version 4.4.1", 244, 890)
                  + line("requires ios 16.0", 244, 980))
        page = title + row + preview + detail
        read = mock.Mock(return_value=screen(page))

        def choose():
            return finder.check_page(self.frames, self.active, read, self.tap, "open-store", set())

        self.assertTrue(choose())
        self.tap.assert_called_once()
        x, y = self.tap.call_args.args[0]
        self.assertAlmostEqual(x, 386/800)
        self.assertAlmostEqual(y, 478/1600)
        self.tap.reset_mock()
        for invalid in (title + preview + detail, title + row, page + row[:1], page + [label("$1.99", 360, 330)],
                        title + [(*row[0][:-1], 54)] + row[1:] + preview + detail,
                        title + row + line("open in app store", 177, 490) + preview + detail,
                        title + row[:3] + line("store", 507, 524) + preview,
                        title + row[1:] + preview, title[:-1] + row + preview, page + [label("help", 390, 464)]):
            read.return_value = screen(invalid)
            self.assertFalse(choose())
        for text in ("sign in", "get", "confirm", "install", "agree", "password", "terms", "garageband"):
            read.return_value = screen(page + line(text, 107, 672))
            self.assertFalse(choose())
        read.side_effect = [screen(page), screen(page + line("confirm", 220, 530))]
        self.assertFalse(choose())
        self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_opt_in_preview_only_targets_the_local_testflight_button(self, _):
        def line(words, x, y):
            return [label(t, x + 110*i, y) for i, t in enumerate(words.split())]
        page = (line("app details", 273, 120) + [label("testflight", 330, 230), label("apple", 320, 292),
                label("free", 296, 354)] + line("open in app store", 166, 464))
        row = line("preview with storekit", 267, 575)
        below = line("version 4.02 requires", 245, 940)
        full = mock.Mock(return_value=screen(page + row + below))
        def preview():
            return finder.check_page(self.frames, self.active, full, self.tap, "preview", set())
        self.assertTrue(preview())
        self.tap.assert_called_once_with((421/800, 589/1600))
        self.tap.reset_mock()
        for invalid in (page, page + row[1:], page[:2] + page[3:] + row, page + row + row[:1],
                        page + row[:2] + line("storekit", 515, 696),
                        page + row + [label("$1.99", 385, 301)],
                        page + row + [label("other", 395, 583)]):
            full.return_value = screen(invalid)
            self.assertFalse(preview())
        for text in ("sign in", "get", "confirm", "install", "accept", "password", "garageband", "terms"):
            full.return_value = screen(page + row + line(text, 107, 722))
            self.assertFalse(preview())
        full.side_effect = [screen(page + row), screen(page + line("confirm", 246, 500))]
        self.assertFalse(preview())
        self.tap.assert_not_called()

    def test_sheet_cannot_count_the_listing_behind_it_as_a_native_product(self):
        observe = session["observe_store_sheet"]
        def frame(*terms):
            return (["testflight-title", "product-details"], [label(t, 280, 306) for t in terms], 800, 1600)
        observed = []
        def compare(frames, active, read, action, predicate, tries):
            self.assertEqual(action, b"T")
            ready = frame("testflight", "apple", "developer", "reviews")
            local = frame("testflight", "apple", "requires", "preview", "storekit")
            for other in (local, frame("testflight", "apple", "preview"),
                          frame("testflight", "apple", "storekit", "reviews")):
                observed.append(predicate(ready, other))
            return (self.frame, (ready, ready)) if predicate(ready, ready) else None
        with mock.patch.object(finder.store, "read_twice", side_effect=compare):
            self.assertTrue(observe(self.frames, self.active, from_finder=True))
        self.assertEqual(observed, [False, False, False])

    @mock.patch("time.sleep")
    def test_web_menu_requires_all_choices_and_stops_before_safari_content(self, _):
        toolbar = screen(self.header + [label("web", 545, 90)] + self.rows)
        heading = [label("iphone", 320, 160), label("catalog", 450, 160)]
        menu = heading + [label(name, 267, 255 + 100*i) for i, name in enumerate(("today", "apps", "games"))]
        phrases = {"learn a new skill", "spot the differences", "test the headline"}
        site = [label("apps.apple.com", 354, 133), label("today", 343, 310),
                label("test", 70, 585), label("the", 180, 585), label("headline", 295, 585)]
        read = mock.Mock(side_effect=[r for s in (toolbar, screen(menu), screen(site)) for r in (s, s)])
        self.tap.side_effect = lambda _: setattr(self.frames, "count", self.frames.count + 1)
        with mock.patch.object(finder, "chart_names", return_value=self.names), \
                mock.patch.object(finder, "today_phrases", return_value=phrases):
            self.assertTrue(finder.browse_web(self.frames, self.active, read, self.tap))
        self.assertEqual([c.args[0] for c in self.tap.call_args_list],
                         [(589/800, 104/1600), (311/800, 269/1600)])
        self.assertNotIn("headline", self.output.getvalue())
        for invalid in (menu[2:], menu[:-1], menu + menu[-1:], menu[:-1] + [label("games", 120, 455)]):
            self.assertIsNone(finder.locate("web-menu", invalid, *self.frame[:2], set()))
        for invalid in (site[1:], site[:2], [site[0]] + site[2:], self.header + site):
            self.assertFalse(finder.locate("web-today", invalid, *self.frame[:2], phrases))

    def test_reference_uses_visible_text_only_and_limits_work(self):
        ref = finder.TodayText()
        ref.feed('<html><head><title>Outside of the story</title></head><body>'
                 '<p class="title">Unrelated navigation text</p>'
                 '<a href="https://elsewhere.example/us/iphone/story/id25"><span class="title">Other news site</span></a>'
                 '<a href="https://apps.apple.com/us/iphone/story/id123"><p class="badge">Apps we love</p>'
                 '<span class="title other"><script>skip this script</script><style>skip this style</style>'
                 '<svg><style>inside another tag</style>no title here</svg>Test the headline</span>'
                 '<p class="description">Apple App Store</p><span class="title">One word</span></a></body></html>')
        self.assertEqual(ref.phrases, {"test the headline"})
        ref.feed('<body><a href="/us/iphone/story/id9"><p class="description">A sample news story with a long title</p></a>')
        self.assertEqual(ref.phrases, {"test the headline", "a sample news story", "with a long title"})
        ref.feed("".join(f'<a href="/us/iphone/story/id9"><span class="title">Another current story {i}</span></a>'
                         for i in range(200)) + "</body>")
        self.assertEqual(len(ref.phrases), 90)

    @mock.patch("time.sleep")
    def test_safari_story_crop_cannot_supply_the_site_or_request_input(self, _):
        width, height = self.frame[:2]
        self.frames.last = (width, height, 0, bytes([66, 98, 0, 255]) * width * height)
        header = [label("apps.apple.com", 350, 129), label("today", 340, 288)]
        headline = [label(s, 40 + i*150, 119) for i, s in enumerate(("find", "new", "headlines"))]
        full = mock.Mock(return_value=screen(header))
        crop = mock.Mock(return_value=screen(headline))
        names = {"find new headlines"}
        def check():
            return finder.check_page(self.frames, self.active, full, self.tap, "web-today", names, crop)
        self.assertTrue(check())
        self.assertEqual([c.args[3][0] for c in crop.call_args_list], [98, 66])
        crop.return_value = screen(header + headline)
        full.return_value = screen(header[1:])
        self.assertFalse(check())
        full.return_value = screen(header + self.header)
        self.assertFalse(check())
        full.return_value = screen(header + headline)
        crop.return_value = screen([])
        self.assertFalse(check())  # A title in the browser toolbar is not a story.
        self.tap.assert_not_called()
        self.assertNotIn("headlines", self.output.getvalue())

    def test_mobile_story_reference_requires_the_expected_apple_page(self):
        url = "https://apps.apple.com/us/iphone/today"
        with mock.patch.object(finder, "build_opener") as client:
            opener = client.return_value.open
            response = opener.return_value.__enter__.return_value
            response.status, response.url = 200, url
            response.read.return_value = (b'<body><a href="/us/iphone/story/id7">'
                                          b'<span class="title">Find new headlines</span></a></body>')
            self.assertEqual(finder.today_phrases(), {"find new headlines"})
            request = opener.call_args.args[0]
            self.assertEqual(request.full_url, url)
            self.assertIn("iPhone", request.get_header("User-agent"))
            self.assertIsNone(request.get_header("Cookie"))
            response.url = "https://example.invalid/"
            self.assertFalse(finder.today_phrases())
            response.url, response.status = url, 404
            self.assertFalse(finder.today_phrases())

    @mock.patch("time.sleep")
    def test_quick_search_needs_both_aligned_labels_and_product_price_is_row_local(self, _):
        intro = self.header + [label("quick", 80, 532), label("searches", 175, 532)]
        hint = ("⌕testflight", 170, 677, 180, 32, 68)
        sibling = label("garageband", 232, 805)
        def find(page, entries):
            return finder.locate(page, entries, *self.frame[:2], set())
        self.assertEqual(find("suggestions", intro + [hint, sibling]), (260/800, 693/1600))
        for invalid in ([hint], [hint, sibling, hint], [hint, label("garageband", 492, 805)],
                        [hint, label("garageband", 232, 622)], [label("testflight1", 170, 677), sibling]):
            self.assertIsNone(find("suggestions", intro + invalid))
        rows = self.header + [label("testflight", 90, 478), label("testflight", 220, 633),
                              label("apple", 216, 682)]
        self.assertIsNone(find("results", rows))
        self.assertIsNone(find("results", rows + [label("free", 590, 850)]))
        self.assertIsNone(find("results", rows + [label("free", 390, 641)]))
        self.assertEqual(find("results", rows + [label("free", 590, 641)]), (264/800, 647/1600))

    @mock.patch("time.sleep")
    def test_chart_crop_can_read_titles_but_never_provide_controls(self, _):
        width, height = self.frame[:2]
        self.frames.last = (width, height, 0, bytes([19, 31, 0, 255]) * width * height)
        full = mock.Mock(return_value=screen(self.header))
        def recognize(action, w, h, pixels, mode):
            self.assertEqual(action, b"A")
            self.assertEqual(len(pixels), w * h)
            self.assertEqual(pixels[0], 31 if mode == "11" else 19)
            return screen([label(name, 21, 180 + i * 50) for i, name in enumerate(self.names)]
                          + [label("paid", 185, 19)])
        self.assertTrue(finder.check_page(self.frames, self.active, full, self.tap, "free", self.names, recognize))
        self.tap.assert_called_once_with((424/800, 317/1600))
        self.tap.reset_mock()
        full.return_value = screen([b for b in self.header if b[0] != "paid"])
        self.assertFalse(finder.check_page(self.frames, self.active, full, self.tap, "free", self.names, recognize))
        self.tap.assert_not_called()
        self.assertNotIn("reader", self.output.getvalue())
        full.return_value = screen(self.header + [label("password", 323, 766)])
        self.assertFalse(finder.check_page(self.frames, self.active, full, self.tap, "free", self.names, recognize))
        self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_loading_discards_the_pair_and_never_hides_a_prompt(self, _):
        loading = screen(self.header + self.rows + [label("loading", 321, 773)])
        self.assertIn("loading", loading[0])
        read = mock.Mock(side_effect=[self.chart, loading, self.chart, self.chart])
        self.assertTrue(finder.check_page(self.frames, self.active, read, self.tap, "free", self.names))
        self.assertEqual(read.call_count, 4)
        self.tap.assert_called_once_with((424/800, 317/1600))
        self.tap.reset_mock()
        read = mock.Mock(return_value=loading)
        self.assertFalse(finder.check_page(self.frames, self.active, read, self.tap, "free", self.names))
        self.assertEqual(read.call_count, 10)
        for flag, word in (("privacy-prompt", "loading"), ("loading", "password"), ("retry", "loading")):
            blocked = (["loading", flag], loading[1] + [label(word, 361, 830)])
            read = mock.Mock(side_effect=[blocked, self.chart, self.chart])
            self.assertFalse(finder.check_page(self.frames, self.active, read, self.tap, "free", self.names))
            self.assertEqual(read.call_count, 1)
        self.tap.assert_not_called()

    @mock.patch("time.sleep")
    def test_no_input_on_a_mixed_page_or_after_losing_foreground(self, _):
        for other in (self.header + self.rows[:2], self.rows, self.header + self.rows + [label("paid", 365, 308)],
                      self.header + self.rows + [label("confirm", 345, 598)],
                      self.header + self.rows + [label("password", 211, 603)]):
            read = mock.Mock(side_effect=[self.chart, screen(other)] * 10)
            self.assertFalse(finder.check_page(self.frames, self.active, read, self.tap, "free", self.names))
        def change(*args):
            self.frames.last = (*self.frame[:2], self.frames.count, b"other")
            self.frames.count += 1
            return self.chart
        self.assertFalse(finder.check_page(self.frames, self.active, change, self.tap, "free", self.names))
        self.active.return_value = False
        self.assertFalse(finder.check_page(self.frames, self.active, change, self.tap, "free", self.names))
        self.tap.assert_not_called()

    def test_native_handoff_needs_the_store_in_front_and_its_own_product_page(self):
        run = session["finder_session"]
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local", RUNNER_OS="Linux",
                   RUNNER_ARCH="ARM64", IDROID_APP_FINDER="1", IDROID_SESSION_GPU="1",
                   IDROID_APP_FINDER_NATIVE="1")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, env, clear=True):
            root = Path(tmp)
            state = root / "root/private/var/idroid"
            state.mkdir(parents=True)
            front = state / "session-front"
            proc, controller = mock.Mock(), mock.Mock()
            product = mock.Mock(return_value=False)
            active = set()

            def wait(_, seconds, ready):
                if (state / "session-finder").exists():
                    (state / "session-finder").unlink()
                    (state / "session-finder-launch").write_text("++")
                    active.add("AppFinder")
                    front.write_bytes(b"A")
                else:
                    active.add("AppStore")
                    front.write_bytes(target)
                self.frames.count += 1
                return ready()

            with mock.patch.dict(run.__globals__, install_probe=mock.Mock(), wait_for=wait,
                                 processes=lambda _: active, observe_store_sheet=product), \
                    mock.patch.object(finder, "browse", return_value=True), \
                    mock.patch.object(finder, "check_page", return_value=True) as control, \
                    mock.patch.object(finder.store, "free_listing", return_value=True):
                for target in (b"U", b"I"):
                    active.clear()
                    (state / "session-finder-launch").unlink(missing_ok=True)
                    self.assertFalse(run(proc, root / "ikernel", controller, self.frames, "AppFinder.ipa"))
                    self.assertEqual(control.call_args.args[4], "open-store")
                    if target == b"U":
                        product.assert_not_called()
                product.assert_called_once_with(self.frames, mock.ANY, from_finder=True, native=True)
                self.assertTrue(product.call_args.args[1]())
                front.write_bytes(b"A")
                self.assertFalse(product.call_args.args[1]())
                controller.sendall.assert_not_called()

    def test_finder_and_store_checks_run_separately(self):
        main = session["main"]
        boot = mock.Mock(return_value=([], False))
        stage = mock.Mock(return_value="app")
        env = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                   RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_APP_FINDER="1", IDROID_SESSION_GPU="1")
        with tempfile.TemporaryDirectory() as tmp, mock.patch("subprocess.run"), \
                mock.patch.dict(os.environ, dict(env, IDROID_LOCAL_DIR=tmp), clear=True), \
                mock.patch.dict(main.__globals__, boot=boot, stage_probe=stage, processes=lambda *_: set()):
            for key in ("IDROID_VERIFY_STORE", "IDROID_STORE_COMPOSITOR", "IDROID_SYSTEM_GPU",
                        "IDROID_IPA_LIFECYCLE", "IDROID_CAMERA_PROBE", "IDROID_WEB_CATALOG"):
                with mock.patch.dict(os.environ, {key: "1"}), self.assertRaises(SystemExit):
                    main()
            stage.assert_not_called()
            main()
            stage.assert_called_once_with(Path(tmp).resolve(), "AppFinder.ipa")
            boot.assert_called_once_with(Path(tmp).resolve(), "app", None, True, phase="finder")
            boot.return_value = (["App Finder browsing"], False)
            with self.assertRaisesRegex(RuntimeError, "unverified App Finder"):
                main()
