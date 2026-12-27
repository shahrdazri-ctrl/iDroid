# SPDX-License-Identifier: GPL-3.0-or-later
"""The manual session accepts only a fresh iPhone and fixed diagnostics."""
import contextlib
import io
import math
import os
from pathlib import Path
import runpy
import socket
import struct
import sys
import tempfile
import threading
import unittest
from unittest import mock


with mock.patch.object(sys, "path", list(sys.path)):
    check = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/iphone-session.py"))


def store_bar():
    return (("store-tabs",), [(s, 45 + i*145, 1450, 70, 24, 96)
                               for i, s in enumerate(check["iphone_store"].TABS)])


class SessionTest(unittest.TestCase):
    def test_restart_request_applies_only_before_home(self):
        inspect = check["inspect"]
        restart = check["RestartBeforeHome"]
        proc, panel = mock.Mock(), mock.Mock(side_effect=RuntimeError("exited"))
        with mock.patch.dict(inspect.__globals__, initial_panel=panel), contextlib.redirect_stdout(io.StringIO()):
            for code in (ord("H"), 1, -9, None, ord("R")):
                proc.poll.return_value = code
                with self.assertRaises(RuntimeError) as caught:
                    inspect(proc, Path("ikernel"), None, None, None, None)
                self.assertEqual(isinstance(caught.exception, restart), code == ord("R"))
            panel.side_effect = None
            panel.return_value = mock.Mock(count=1, on=True)
            with mock.patch.dict(inspect.__globals__, wait_for=mock.Mock(side_effect=RuntimeError("after Home"))):
                with self.assertRaisesRegex(RuntimeError, "after Home") as caught:
                    inspect(proc, Path("ikernel"), None, None, None, None, phase="finder")
                self.assertNotIsInstance(caught.exception, restart)

    def test_restart_before_home_recreates_links_only_once_and_keeps_data(self):
        boot = check["boot"]
        restart = check["RestartBeforeHome"]
        once = mock.Mock()
        with tempfile.TemporaryDirectory() as temp, contextlib.redirect_stdout(io.StringIO()), \
                mock.patch.dict(boot.__globals__, boot_once=once, processes=lambda *_: set()), \
                mock.patch.dict(os.environ, IDROID_TARGET="local", IDROID_LOCAL_DIR=temp), \
                mock.patch("subprocess.run") as stop:
            home = Path(temp).resolve()
            marker = home / "ikernel.reboot"
            state = home / "root/private/var/idroid"
            state.mkdir(parents=True)
            args = (home, "job", "developer", True, "store-gpu")
            saved = state / "other"
            saved.write_text("unchanged")
            for contents in (b"restart\n", None):
                if contents:
                    marker.write_bytes(contents)
                for name in ("session-content", "session-primary", "session-front"):
                    (state / name).touch()
                once.reset_mock()
                once.side_effect = [restart("start over"), ([], False)]
                self.assertEqual(boot(*args), ([], False))
                self.assertEqual(once.call_args_list, [mock.call(*args), mock.call(*args)])
                self.assertFalse(marker.exists())
                self.assertEqual(list(state.iterdir()), [saved])
                self.assertEqual(saved.read_text(), "unchanged")
            self.assertEqual(stop.call_count, 2)
            once.reset_mock()
            once.side_effect = restart("loop")
            with self.assertRaises(restart):
                boot(*args)
            self.assertEqual(once.call_count, 2)
            stop.reset_mock()
            for bad in (b"halt\n", b"restart\nx", b"restart", b""):
                marker.write_bytes(bad)
                once.reset_mock()
                with self.assertRaises(restart):
                    boot(*args)
                once.assert_called_once_with(*args)
                self.assertEqual(marker.read_bytes(), bad)
            marker.unlink()
            marker.symlink_to(saved)
            with self.assertRaises(restart):
                boot(*args)
            marker.unlink()
            with mock.patch.dict(os.environ, IDROID_TARGET="shell"), \
                    self.assertRaisesRegex(RuntimeError, "disposable local iPhone"):
                boot(*args)
            stop.assert_not_called()

    def test_reopen_signup_once_only_after_exit_and_keep_first_failure(self):
        signup = check["signup_launch"]
        for active, closed, running, front, attempts in (
                (True, False, True, True, 1), (False, False, False, False, 2),
                (False, False, True, False, 1), (False, False, False, True, 1),
                (False, True, False, False, 1)):
            launch = mock.Mock(side_effect=(active, True))
            frames = mock.Mock(closed=closed)
            with mock.patch.dict(signup.__globals__, launch=launch,
                                 processes=lambda *_: {"MobileSafari"} if running else set(),
                                 foreground=lambda *_: front), contextlib.redirect_stdout(io.StringIO()):
                self.assertIs(signup(None, None, None, frames), active)
                self.assertEqual(launch.call_args_list,
                                 [mock.call(None, None, None, frames, "MobileSafari", b"U")] * attempts)

    def test_reboot_requires_an_existing_marker_and_persisted_preferences(self):
        read = check["previous_session"]
        reopen = check["reopen_developer"]
        with tempfile.TemporaryDirectory() as temp, contextlib.redirect_stdout(io.StringIO()):
            home = Path(temp)
            var = home / "root/private/var"
            doc = var / "mobile/Containers/Data/Application/probe/Documents"
            doc.mkdir(parents=True)
            (var / "idroid").mkdir()
            path = doc / "DevProbe-previous"
            self.assertEqual(read(var), "??")
            for invalid in (b"+++", b"+", b"OK", b"\xff+"):
                path.write_bytes(invalid)
                self.assertEqual(read(var), "??")
            path.write_bytes(b"++")
            with self.assertRaisesRegex(RuntimeError, "fresh marker"):
                reopen(None, home / "ikernel", None)
            another = doc.parent.parent / "other/Documents/DevProbe-previous"
            another.parent.mkdir(parents=True)
            another.write_bytes(b"--")
            self.assertEqual(read(var), "??")
            another.unlink()
            for result in (b"-+", b"+-", b"++"):
                path.write_bytes(b"--")
                frames = mock.Mock(count=1)
                def update(proc, seconds, condition):
                    self.assertFalse(condition())
                    path.write_bytes(result)
                    frames.count += 1
                    return condition()
                with mock.patch.dict(reopen.__globals__, {"foreground": lambda *a: True, "wait_for": update}):
                    if result == b"++":
                        reopen(None, home / "ikernel", frames)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "lost on reboot"):
                            reopen(None, home / "ikernel", frames)
                (var / "idroid/session-dev").unlink()

    def test_service_registration_needs_a_live_address_and_service_dns(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()) as log:
            home = Path(folder)
            report = check["service_registration"]
            path = home / "root/private/var/idroid/session-service"
            path.parent.mkdir(parents=True)
            self.assertFalse(report(home))
            for raw in (b"++++", b"+-++", b"-++-"):
                path.write_bytes(raw)
                self.assertTrue(report(home))
            for raw in (b"--++", b"++-+", b"+-+", b"+D++", b"+-++*", b"192.0.2.1"):
                path.write_bytes(raw)
                self.assertFalse(report(home))
            self.assertNotIn("192.0.2.1", log.getvalue())

    def test_store_content_and_primary_route_diagnostics_are_fixed_and_independent(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()) as log:
            home = Path(folder)
            state = home / "root/private/var/idroid"
            state.mkdir(parents=True)
            (state / "session-service").write_bytes(b"+-++")
            (state / "session-primary").write_bytes(b"----")
            self.assertTrue(check["service_registration"](home))
            self.assertIn("IPv4 primary interface  unavailable  service  unavailable", log.getvalue())
            (state / "session-primary").write_bytes(b"++--")
            self.assertTrue(check["service_registration"](home))
            self.assertIn("IPv4 primary interface  ok  service  ok", log.getvalue())
            for data in (b"++++", b"+DST", b"----", b"+++", b"+++++", b"private"):
                (state / "session-content").write_bytes(data)
                self.assertEqual(check["store_transport"](home), data == b"++++")
            self.assertIn("web catalog  DNS error", log.getvalue())
            self.assertIn("artwork  TLS error", log.getvalue())
            self.assertNotIn("private", log.getvalue())

    def test_system_resolver_keeps_names_and_addresses_out_of_its_input(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()) as log:
            home = Path(folder)
            report = check["system_resolver"]
            path = home / "root/private/var/idroid/session-resolver"
            path.parent.mkdir(parents=True)
            self.assertFalse(report(home))
            for raw in (b"++++", b"+D+T", b"---+", b"+++", b"+++++", b"192.0.2.1"):
                path.write_bytes(raw)
                self.assertEqual(report(home), raw == b"++++")
            self.assertIn("apps.apple.com  DNS error", log.getvalue())
            self.assertIn("testflight.apple.com  timeout", log.getvalue())
            self.assertNotIn("192.0.2.1", log.getvalue())

    def test_account_transport_reports_only_validated_connection_states(self):
        with contextlib.redirect_stdout(io.StringIO()) as output:
            report = check["account_transport"]
            self.assertTrue(report(b"++++"))
            self.assertFalse(report(b"+DST"))
            self.assertIn("idmsa.apple.com  TLS error", output.getvalue())
            base = b"IXAC++-R+DH+++-++++"
            self.assertEqual(check["report"](base + b"+++-"), "++-R+DH+++-++++")
            self.assertIn("gsa.apple.com  unavailable", output.getvalue())
            for invalid in (b"+++\xff", b"++++private", b"+++", b"nope", b"++H+"):
                self.assertFalse(report(invalid))
                with self.assertRaises(RuntimeError):
                    check["report"](base + invalid)
            self.assertNotIn("private", output.getvalue())
            self.assertNotIn("nope", output.getvalue())

    def test_combined_report_keeps_hardware_and_transport_independent(self):
        base = b"IXAS++-R+DH+++-++++++++"
        with contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(check["report"](base + b"+DST+-"), "++-R+DH+++-++++")
            self.assertIn("Local iPhone  model and board  ok", output.getvalue())
            self.assertIn("hardware and service paths  unavailable", output.getvalue())
            self.assertIn("Store diagnostic  TLS  artwork  TLS error", output.getvalue())
            self.assertIn("gsa.apple.com  ok", output.getvalue())
            for invalid in (b"+++", b"+++++S", b"private", b"++++++\n", b"++++\xff-", b"++H+++"):
                with self.assertRaises(RuntimeError):
                    check["report"](base + invalid)
            self.assertNotIn("private", output.getvalue())

    def test_cpu_compositor_uses_panel_options_even_with_metal_apps(self):
        render = check["rendering_args"]
        self.assertEqual(render(False), ["--system-env", "CA_DISABLE_ASYNCHRONOUS=1"])
        args = render(True)
        self.assertEqual(args[::2], ["--system-env"] * 8)
        self.assertEqual(set(args[1::2]), {
            "CA_DISABLE_ASYNCHRONOUS=1", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
            "CA_DISABLE_COMPRESSED_CG_IMAGES=1", "RB_DISABLE_GPU=1", "CA_DISABLE_COMPUTE_BLUR=1",
            "CA_DISABLE_BACKDROP_COMPUTE=1", "CA_DISABLE_COMPUTE_COPY_BASE_MIP=1",
            "CA_DISABLE_COMPUTE_DOWNSAMPLE_BLUR=1",
        })

    def test_offscreen_session_is_explicit_and_confined_to_tested_programs(self):
        session = check["gpu_session"]
        with tempfile.TemporaryDirectory() as work, mock.patch("subprocess.Popen") as launch, \
                mock.patch("pathlib.Path.resolve", return_value=Path("/fixture/gpu-host")), \
                mock.patch.dict(session.__wrapped__.__globals__, {"wait_for": mock.Mock(return_value=True)}), \
                contextlib.redirect_stdout(io.StringIO()):
            with session(work, False) as args:
                self.assertEqual(args, [])
            launch.assert_not_called()
            proc = launch.return_value
            proc.poll.return_value = None
            with session(work, True) as args:
                self.assertEqual(args, ["--gpu", str(Path(work) / "gpu"), "--gpu-only", "cameracaptured",
                                        "--gpu-only", "DevRunner", "--gpu-only", "Preferences",
                                        "--gpu-only", "AppStore", "--gpu-only", "Camera"])
                self.assertNotIn("--display", launch.call_args.args[0])
                self.assertLessEqual(set(launch.call_args.kwargs["env"]),
                                     {"PATH", "HOME", "LC_ALL", "TMPDIR", "VK_DRIVER_FILES"})
                proc.terminate.assert_not_called()
            proc.terminate.assert_called_once()
            proc.wait.assert_called_once()
            with tempfile.TemporaryDirectory() as camera, mock.patch.dict(os.environ, IDROID_CAMERA_PROBE="1"):
                with session(camera, False) as options:
                    self.assertEqual(options, [])
                with session(camera, True) as options:
                    self.assertEqual(options, ["--gpu", str(Path(camera) / "gpu"), "--gpu-not", "backboardd"])
                    self.assertNotIn("--display", launch.call_args.args[0])

    def test_store_only_composition_counts_events_without_printing_trace_data(self):
        render, session = check["rendering_args"], check["gpu_session"]
        args = render(True, True)
        self.assertIn("CA_VIBRANT_CLAMP_LIMIT=1", args)
        self.assertNotIn("CA_DISABLE_ASYNCHRONOUS=1", args)
        self.assertIn("RB_DISABLE_GPU=1", args)
        with tempfile.TemporaryDirectory() as work, mock.patch("subprocess.Popen") as launch, \
                mock.patch("pathlib.Path.resolve", return_value=Path("/fixture/gpu-host")), \
                mock.patch.dict(session.__wrapped__.__globals__, wait_for=lambda *args: True), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            launch.return_value.poll.return_value = None
            with session(work, True, True) as options:
                self.assertEqual(options, ["--gpu", str(Path(work) / "gpu")])
                self.assertIn("--trace-frames", launch.call_args.args[0])
                with (Path(work) / "gpu.log").open("ab") as log:
                    log.write(b"frame: op=swap surface=123456\nframe: op=present surface=234567\n"
                              b"unrelated private text\npipeline refused: private\n")
            self.assertIn("1 1 1 0", output.getvalue())
            self.assertNotIn("private", output.getvalue())
            self.assertNotIn("123456", output.getvalue())
            launch.return_value.terminate.assert_called_once()
            with tempfile.TemporaryDirectory() as quiet, mock.patch.dict(os.environ, IDROID_STORE_QUIET="1"):
                with session(quiet, True, True) as options:
                    self.assertEqual(options, ["--gpu", str(Path(quiet) / "gpu")])
                    self.assertEqual(launch.call_args.args[0], ["/fixture/gpu-host", str(Path(quiet) / "gpu")])
            self.assertEqual(output.getvalue().count("Display events"), 1)

    def test_store_compositor_uses_the_same_logical_layout_at_both_s23_scales(self):
        for flag, expected in (("1", "1080x2316@3"), ("0", "720x1544@2"), ("other", "720x1544@2")):
            with mock.patch.dict(os.environ, IDROID_STORE_FHD=flag):
                spec = check["store_display"]()
                self.assertEqual(spec, expected)
                pixels, scale = spec.split("@")
                self.assertEqual([int(side) / int(scale) for side in pixels.split("x")], [360, 772])
                with mock.patch.dict(os.environ, IDROID_STORE_IPHONE14="1"):
                    self.assertEqual(check["store_display"](), "1170x2532@3")

    def test_full_display_mode_keeps_the_normal_session_and_no_store_verification(self):
        main = check["main"]
        with tempfile.TemporaryDirectory() as work, mock.patch("subprocess.run") as run, \
                mock.patch.dict(os.environ, GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                                RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_LOCAL_DIR=work,
                                IDROID_SYSTEM_GPU="1", IDROID_SESSION_GPU="1", clear=True):
            boot = mock.Mock(return_value=([], False))
            with mock.patch.dict(main.__globals__, processes=lambda *_: set(), boot=boot,
                                 stage_probe=mock.Mock(return_value="fixture"), prepare_reboot=mock.Mock()):
                for key, value in (("IDROID_SESSION_GPU", "0"), ("IDROID_VERIFY_STORE", "1"),
                                   ("IDROID_STORE_COMPOSITOR", "1")):
                    with mock.patch.dict(os.environ, {key: value}), self.assertRaises(SystemExit):
                        main()
                boot.assert_not_called()
                run.assert_not_called()
                main()
                home = Path(work).resolve()
                run.assert_called_once_with(["build/host/fwprep", "locale", "-root", str(home / "root"),
                                             "-reducetransparency", "no"], check=True)
                self.assertEqual(boot.call_args_list, [mock.call(home, "fixture", "fixture", True),
                                                       mock.call(home, None, None, True)])

    def test_store_compositor_requires_separate_consent_and_never_stages_a_probe(self):
        main = check["main"]
        with tempfile.TemporaryDirectory() as work, mock.patch("subprocess.run") as run, \
                mock.patch.dict(os.environ, GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                                RUNNER_OS="Linux", RUNNER_ARCH="ARM64", IDROID_LOCAL_DIR=work,
                                IDROID_STORE_COMPOSITOR="1", IDROID_SESSION_GPU="1", IDROID_VERIFY_STORE="1",
                                IDROID_IPA_LIFECYCLE="0", IDROID_CAMERA_PROBE="0", IDROID_STOCK_STORE_JOB="0"):
            boot, stage = mock.Mock(return_value=([], False)), mock.Mock()
            with mock.patch.dict(main.__globals__, processes=lambda kernel: set(), boot=boot, stage_probe=stage):
                for key, value in (("IDROID_VERIFY_STORE", "0"), ("IDROID_SESSION_GPU", "0"),
                                   ("IDROID_IPA_LIFECYCLE", "1"), ("IDROID_CAMERA_PROBE", "1")):
                    with mock.patch.dict(os.environ, {key: value}), self.assertRaises(SystemExit):
                        main()
                boot.assert_not_called()
                main()
                boot.assert_called_once_with(Path(work).resolve(), None, None, True, phase="store-gpu")
                self.assertEqual([c.args[0][0] for c in run.call_args_list], ["build/host/fwprep"])
                with mock.patch.dict(os.environ, IDROID_STOCK_STORE_JOB="1"):
                    with mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR="0"), self.assertRaises(SystemExit):
                        main()
                    with mock.patch.dict(main.__globals__, processes=lambda kernel: {"launchd"}), self.assertRaises(SystemExit):
                        main()
                    self.assertEqual(run.call_count, 1)
                    main()
                    self.assertEqual(run.call_args.args[0][-2], "^TestDisposableStoreJob$")
                    self.assertTrue(run.call_args.kwargs["check"])
                for service in ("stock_store_job", "commcenter", "adprivacyd", "networkserviceproxy", "symptomsd"):
                    with mock.patch.dict(os.environ, IDROID_STOCK_STORE_JOB=service):
                        with mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR="0"), self.assertRaises(SystemExit):
                            main()
                        main()
                        self.assertEqual(run.call_args.args[0][-2], "^TestDisposableStoreJob$")
                with mock.patch.dict(os.environ, IDROID_STOCK_STORE_JOB="other"), self.assertRaises(SystemExit):
                    main()
                with mock.patch.dict(os.environ, IDROID_STOCK_STORE_JOB="store_product_firmware"):
                    with self.assertRaises(SystemExit):
                        main()
                    with mock.patch.dict(os.environ, IDROID_STORE_PRODUCT="1"):
                        for key, value in (("IDROID_STORE_SETTINGS", "1"), ("IDROID_STORE_REBOOT", "1"),
                                           ("IDROID_VERIFY_STORE", "0"), ("IDROID_STORE_COMPOSITOR", "0")):
                            with mock.patch.dict(os.environ, {key: value}), self.assertRaises(SystemExit):
                                main()
                        boot.reset_mock()
                        main()
                        boot.assert_called_once_with(Path(work).resolve(), None, None, True, phase="store-gpu")
                        self.assertEqual(run.call_args.args[0][-2], "^TestDisposableStoreJob$")
                with mock.patch.dict(os.environ, IDROID_STOCK_STORE_JOB="stock_store_job", IDROID_STORE_PRODUCT="1"):
                    boot.reset_mock()
                    main()
                    boot.assert_called_once_with(Path(work).resolve(), None, None, True, phase="store-gpu")
                    self.assertEqual(run.call_args.args[0][-2], "^TestDisposableStoreJob$")
                    for key, value in (("IDROID_STORE_REBOOT", "1"), ("IDROID_STORE_SETTINGS", "1"),
                                       ("IDROID_STOCK_STORE_JOB", "commcenter"), ("IDROID_STORE_SEARCH", "1")):
                        with mock.patch.dict(os.environ, {key: value}), self.assertRaises(SystemExit):
                            main()
                with mock.patch.dict(os.environ, IDROID_STORE_OVERLAY="1"), self.assertRaises(SystemExit):
                    main()
                with mock.patch.dict(os.environ, IDROID_STORE_TRANSFER="1"), self.assertRaises(SystemExit):
                    main()
                with mock.patch.dict(os.environ, IDROID_STORE_AFTER_STOREKIT="1"):
                    with mock.patch.dict(os.environ, IDROID_STORE_OVERLAY="1", IDROID_STORE_TRANSFER="1"), \
                            self.assertRaises(SystemExit):
                        main()
                    for key, value in (("IDROID_STORE_COMPOSITOR", "0"), ("IDROID_STOCK_STORE_JOB", "adprivacyd"),
                                       ("IDROID_STORE_REBOOT", "1")):
                        with mock.patch.dict(os.environ, {key: value}), self.assertRaises(SystemExit):
                            main()
                    boot.reset_mock()
                    main()
                    boot.assert_called_once_with(Path(work).resolve(), None, None, True, phase="store-gpu")
                    self.assertEqual(run.call_args.args[0][0], "build/host/fwprep")
                    with mock.patch.dict(os.environ, IDROID_STORE_OVERLAY="1"):
                        boot.reset_mock()
                        main()
                        boot.assert_called_once_with(Path(work).resolve(), None, None, True, phase="store-gpu")
                with mock.patch.dict(os.environ, IDROID_STORE_REBOOT="1"), \
                        mock.patch.dict(main.__globals__, prepare_reboot=mock.Mock()) as env:
                    boot.reset_mock()
                    with mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR="0"), self.assertRaises(SystemExit):
                        main()
                    with mock.patch.dict(os.environ, IDROID_STOCK_STORE_JOB="commcenter"), self.assertRaises(SystemExit):
                        main()
                    boot.assert_not_called()
                    main()
                    home = Path(work).resolve()
                    self.assertEqual(boot.call_args_list, [
                        mock.call(home, None, None, True, phase="store-prep"),
                        mock.call(home, None, None, True, phase="store-gpu")])
                    env["prepare_reboot"].assert_called_once_with(home, None)
                with mock.patch.dict(os.environ, IDROID_STORE_QUIET="1"):
                    for key, value in (("IDROID_STORE_COMPOSITOR", "0"), ("IDROID_STOCK_STORE_JOB", "commcenter"),
                                       ("IDROID_STORE_AFTER_STOREKIT", "1"), ("IDROID_STORE_REBOOT", "1"),
                                       ("IDROID_STORE_SEARCH", "1"), ("IDROID_STORE_PRODUCT", "1"),
                                       ("IDROID_STORE_IPHONE14", "1"), ("IDROID_STORE_APPS", "1"),
                                       ("IDROID_STORE_SETTINGS", "1")):
                        with mock.patch.dict(os.environ, {key: value}), self.assertRaises(SystemExit):
                            main()
                    boot.reset_mock()
                    main()
                    boot.assert_called_once_with(Path(work).resolve(), None, None, True, phase="store-gpu")
                boot.return_value = (["category browsing"], False)
                with self.assertRaisesRegex(RuntimeError, "category browsing"):
                    main()
                stage.assert_not_called()

    def test_store_prep_cannot_open_the_store_or_install_an_app(self):
        inspect = check["inspect"]
        steps = mock.Mock()
        methods = {name: getattr(steps, name) for name in (
            "wait_for", "panel", "request_service_report", "launch", "report", "service_registration",
            "verify_store", "network_evidence", "system_resolver", "store_transport", "sideload")}
        with mock.patch.dict(inspect.__globals__, methods), contextlib.redirect_stdout(io.StringIO()), \
                mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR="1", IDROID_VERIFY_STORE="1"):
            self.assertEqual(inspect(None, Path("/test/ikernel"), mock.Mock(), Path("/test/panel"),
                                     None, None, None, "store-prep"), ([], False))
        steps.request_service_report.assert_called_once()
        steps.store_transport.assert_called_once()
        steps.verify_store.assert_not_called()
        steps.launch.assert_not_called()
        steps.sideload.assert_not_called()

    def test_offscreen_session_fails_and_stops_if_device_never_becomes_ready(self):
        session = check["gpu_session"]
        with tempfile.TemporaryDirectory() as work, mock.patch("subprocess.Popen") as launch, \
                mock.patch("pathlib.Path.resolve", return_value=Path("/fixture/gpu-host")), \
                mock.patch.dict(session.__wrapped__.__globals__, {"wait_for": mock.Mock(return_value=False)}):
            launch.return_value.poll.return_value = None
            with self.assertRaisesRegex(RuntimeError, "no offscreen GPU device"), session(work, True):
                self.fail("should not start the guest")
            launch.return_value.terminate.assert_called_once()

    def test_unreadable_camera_sheet_and_failed_taps_do_not_prevent_reboot_checks(self):
        inspect = check["inspect"]
        steps = mock.Mock()
        steps.report.return_value = "+++++"
        steps.sideload.side_effect = RuntimeError("private diagnostic")
        steps.capture_probe.return_value = False
        names = ("wait_for", "panel", "request_service_report", "launch", "report", "service_registration",
                 "signup_launch", "network_evidence", "system_resolver", "store_transport", "sideload",
                 "developer_session", "document_session", "capture_probe", "home_button", "camera_session")
        methods = {name: getattr(steps, name) for name in names}
        output = io.StringIO()
        with mock.patch.dict(inspect.__globals__, methods), \
                mock.patch.dict(os.environ, IDROID_CAMERA_PROBE="1", IDROID_IPA_LIFECYCLE="0"), \
                contextlib.redirect_stdout(output):
            failed, wide = inspect(None, Path("/test/ikernel"), mock.Mock(), Path("/test/panel"),
                                   object(), object(), camera=object())
        self.assertFalse(wide)
        self.assertEqual(failed, ["CameraProbe video delivery", "LaunchProbe run 1"])
        self.assertNotIn("private diagnostic", output.getvalue())
        self.assertEqual([c[0] for c in steps.mock_calls if c[0] in names][-6:],
                         ["sideload", "developer_session", "document_session", "capture_probe",
                          "home_button", "camera_session"])

    def test_developer_session_reports_flags_only(self):
        with tempfile.TemporaryDirectory() as temp:
            mobile = Path(temp)
            results = check["developer_results"]
            with self.assertRaises(ValueError):
                check["stage_probe"](mobile, "another.ipa")
            doc = mobile / "Containers/Data/Application/probe/Documents"
            doc.mkdir(parents=True)
            for key, data in (("view", "+"), ("store", "-"), ("local", "+-+"), ("cameras", "+++"),
                              ("metal", "+"), ("clear", "+"), ("draw", "-")):
                (doc / ("DevProbe-" + key)).write_text(data)
            self.assertEqual(results(mobile), "+-+-++++++-")
            (doc / "DevProbe-store").write_text("+extra")
            (doc / "DevProbe-local").write_bytes(b"+\x00-")
            (doc / "DevProbe-cameras").unlink()
            (doc / "other").write_text("+++")
            (doc / "DevProbe-cameras").symlink_to("other")
            self.assertEqual(results(mobile), "+" + "?" * 7 + "++-")
            (doc / "DevProbe-view").write_text("-")
            self.assertEqual(results(mobile), "?" * 11)

    def test_storefront_comparison_never_reuses_a_previous_launch_or_prints_a_value(self):
        sample = check["storefront_sample"]
        with tempfile.TemporaryDirectory() as temp, mock.patch.dict(sample.__globals__, wait_for=lambda *_: None):
            docs = Path(temp)
            (docs / "DevProbe-storefront").write_text("-+-+")
            (docs / "DevProbe-restarted-storefront").write_text("private")
            first, second = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(first):
                sample(None, docs, False)
            with contextlib.redirect_stdout(second):
                sample(None, docs, True)
            self.assertIn("payment queue unavailable StoreKit 2 ok queue after unavailable queue after 3s ok",
                          first.getvalue())
            self.assertEqual(second.getvalue().count("unknown"), 4)
            self.assertNotIn("private", second.getvalue())

    def test_phone_profile_outputs_flags_only_and_checks_each_display(self):
        report = check["app_platform"]
        with tempfile.TemporaryDirectory() as temp:
            docs = Path(temp)
            (docs / "DevProbe-platform").write_text("++++++++-")
            (docs / "DevProbe-request").write_text("++")
            (docs / "DevProbe-webkit").write_text("private")
            (docs / "DevProbe-profile").write_text("++++++-+")
            first, second = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(first):
                report(docs, False)
            self.assertIn("platform expected points ok", first.getvalue())
            self.assertIn("Apple ID request created ok empty scopes ok", first.getvalue())
            self.assertIn("public profile board ok", first.getvalue())
            self.assertIn("public profile processor counts unavailable", first.getvalue())
            self.assertNotIn("private", first.getvalue())
            self.assertEqual(first.getvalue().count("local WebKit"), 4)
            (docs / "DevProbe-platform").write_text("+++++++-+")
            (docs / "DevProbe-profile").write_text("private!")
            stock = io.StringIO()
            with mock.patch.dict(os.environ, {"IDROID_STORE_IPHONE14": "1"}), contextlib.redirect_stdout(stock):
                report(docs, False)
            self.assertIn("platform expected points ok", stock.getvalue())
            self.assertIn("public profile machine unknown", stock.getvalue())
            self.assertNotIn("private", stock.getvalue())
            with contextlib.redirect_stdout(second):
                report(docs, True)
            self.assertIn("platform expected points ok", second.getvalue())
            self.assertNotIn("local WebKit", second.getvalue())

    def test_document_checks_use_only_one_known_fixture_and_a_fresh_reboot_result(self):
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            var = home / "root/private/var"
            root = var / "mobile/Containers/Data/Application"
            docs = root / "test/Documents"
            docs.mkdir(parents=True)
            locate = check["developer_documents"]
            self.assertIsNone(locate(var))
            (docs / "DevProbe-view").write_bytes(b"+")
            (docs / "DevProbe-read").write_bytes(b"++")
            self.assertEqual(locate(var), docs)
            (root / "duplicate").symlink_to(docs.parent)
            self.assertIsNone(locate(var))
            (root / "duplicate").unlink()
            test = check["document_session"]
            for state, text in [(b"+unexpected", "unknown"), (b"-+", "unavailable"), (b"+-", "ok")]:
                (docs / "DevProbe-reread").write_bytes(state)
                output = io.StringIO()
                with mock.patch.dict(test.__globals__, {"wait_for": lambda p, s, ready: ready()}), \
                        contextlib.redirect_stdout(output):
                    test(None, home / "ikernel", None, reboot=True)
                self.assertIn("after reboot " + text, output.getvalue())
                self.assertNotIn("unexpected", output.getvalue())
                self.assertFalse((docs / "DevProbe-open").exists())

    def test_offline_mix_requires_a_new_export_on_reboot_and_reports_only_stages(self):
        session = check["document_session"]
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            docs = home / "root/private/var/mobile/Containers/Data/Application/test/Documents"
            docs.mkdir(parents=True)
            (docs / "DevProbe-view").write_bytes(b"+")
            (docs / "DevProbe-read").write_bytes(b"++")
            (docs / "DevProbe-reread").write_bytes(b"++")
            (docs / "DevProbe-mix").write_bytes(b"+++")
            for reboot, marker, status in ((False, b"---", "engine ok export ok stereo samples ok"),
                                            (True, b"++-", "engine ok export ok stereo samples unavailable"),
                                            (True, b"+++secret", "engine unknown export unknown stereo samples unknown")):
                (docs / "DevProbe-remix").write_bytes(marker)
                out = io.StringIO()
                with mock.patch.dict(session.__globals__, wait_for=lambda p, s, ready: ready(),
                                     foreground=lambda *_: False), contextlib.redirect_stdout(out):
                    session(None, home / "ikernel", None, reboot=reboot)
                self.assertIn(status, out.getvalue())
                self.assertNotIn("secret", out.getvalue())

    def test_sampler_uses_separate_fresh_fixed_results_without_reading_audio(self):
        run = check["check_instrument"]
        with tempfile.TemporaryDirectory() as temp, contextlib.redirect_stdout(io.StringIO()) as log:
            docs = Path(temp)
            for reboot, path, value, status in (
                    (False, "sampler", b"+++", "sample load ok idle silence ok MIDI response ok"),
                    (True, "sampler-reopened", b"++-", "sample load ok idle silence ok MIDI response unavailable"),
                    (True, "sampler-reopened", b"+++private", "sample load unknown idle silence unknown MIDI response unknown")):
                marker = docs / ("DevProbe-" + path)
                trigger = docs / ("DevProbe-replay" if reboot else "DevProbe-play")
                def wait(proc, seconds, ready):
                    self.assertTrue(trigger.is_file())
                    trigger.unlink()
                    marker.write_bytes(value)
                    return ready()
                with mock.patch.dict(run.__globals__, wait_for=wait):
                    run(None, docs, reboot)
                    self.assertIn(status, log.getvalue())
                    run(None, docs, reboot)
                    self.assertFalse(trigger.exists())
                    marker.unlink()
            self.assertIn("previous result ignored", log.getvalue())
            self.assertNotIn("private", log.getvalue())

    def test_browser_verifies_a_fresh_result_only_after_reading_on_reboot(self):
        session = check["document_session"]
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            docs = home / "root/private/var/mobile/Containers/Data/Application/test/Documents"
            docs.mkdir(parents=True)
            (docs / "DevProbe-view").write_bytes(b"+")
            read = docs / "DevProbe-reread"
            trigger = docs / "DevProbe-browse"
            out = io.StringIO()
            def wait(proc, seconds, condition):
                if trigger.is_file():
                    (docs / "DevProbe-browser").write_bytes(b"+")
                    (docs / "DevProbe-revealed").write_bytes(b"+-")
                return condition()
            seen = mock.Mock()
            with contextlib.redirect_stdout(out), mock.patch.dict(session.__globals__, {
                    "foreground": lambda *args: True, "document_markers": seen, "wait_for": wait}):
                read.write_bytes(b"-+")
                frames = mock.Mock(count=51)
                session(None, home / "ikernel", frames, reboot=True)
                self.assertFalse(trigger.exists())
                read.write_bytes(b"++")
                session(None, home / "ikernel", frames, reboot=True)
                session(None, home / "ikernel", frames, reboot=True)
            seen.assert_called_once_with(None, home / "ikernel", frames, "Browser", b"D", 51)
            self.assertIn("reveal completed ok", out.getvalue())
            self.assertIn("same location unavailable", out.getvalue())
            self.assertIn("stale markers", out.getvalue())
            self.assertNotIn("UIDocument open", out.getvalue())

    def test_document_open_requires_fresh_in_place_reveal_and_fixed_flags(self):
        browse = check["browse_project"]
        for raw, expected in ((b"+++", "open ok CAF data ok close ok"),
                              (b"+--", "open ok CAF data unavailable close unavailable"),
                              (b"secret", None)):
            with self.subTest(raw=raw), tempfile.TemporaryDirectory() as temp:
                docs = Path(temp)
                track = docs / "DevProbe-track"
                track.write_bytes(b"+++")
                out = io.StringIO()
                def wait(proc, seconds, condition):
                    (docs / "DevProbe-browser").write_bytes(b"+")
                    (docs / "DevProbe-revealed").write_bytes(b"++")
                    track.write_bytes(raw)
                    return condition()
                with contextlib.redirect_stdout(out), mock.patch.dict(browse.__globals__, {
                        "foreground": lambda *args: True, "document_markers": mock.Mock(), "wait_for": wait}):
                    browse(None, None, mock.Mock(count=6), docs)
                    self.assertEqual(out.getvalue().strip(), "Browser  stale markers")
                    self.assertFalse((docs / "DevProbe-browse").exists())
                    track.unlink()
                    browse(None, None, mock.Mock(count=6), docs)
                if expected:
                    self.assertIn("UIDocument " + expected, out.getvalue())
                else:
                    self.assertNotIn("open ok", out.getvalue())
                    self.assertNotIn("secret", out.getvalue())

    def test_files_observation_does_not_select_or_log_files(self):
        flags = check["screen_flags"]
        self.assertEqual(flags(b"F", "On My iPhone\niCloud Drive\nPrivate project\nTrack 2.caf\nTrack 11.caf"),
                         ("on-my-iphone", "icloud-drive", "test-tracks"))
        self.assertEqual(flags(b"F", "Track 1\nTrack 1\nTrack 99\nUndisclosed Name"), ())
        self.assertEqual(flags(b"P", "On My iPhone\nStudio Session\nTrack 1\nTrack 2"), ())
        markers = check["document_markers"]
        frames = mock.Mock(last=(800, 1600, 0, b"fixture"))
        state = iter((True, False, False))
        output = io.StringIO()
        with mock.patch.object(check["panel"], "touch") as touch, contextlib.redirect_stdout(output), \
                mock.patch.dict(markers.__globals__, {"wait_for": lambda *args: next(state),
                                "read_panel": lambda *args: (("test-tracks",), [("secret",)])}):
            markers(None, None, frames, "Picker", b"D", 0)
            touch.assert_not_called()
        self.assertIn("settled test-tracks", output.getvalue())
        self.assertNotIn("secret", output.getvalue())

    def test_launch_probe_input_requires_the_current_fixture_surface(self):
        ready, button = check["probe_ready"], check["probe_button"]
        first = (320, 600, 0, bytes((46, 31, 143, 255)) * (320*600))
        second = (320, 600, 0, bytes((20, 112, 84, 255)) * (320*600))
        for taps, frame in enumerate((first, second)):
            self.assertTrue(button(frame, taps))
            for count in (1 - taps, 2, -1):
                self.assertFalse(button(frame, count))
            covered = bytearray(frame[3])
            offset = (320*300 + 32)*4
            covered[offset:offset+4] = bytes(4)
            for bad in (None, (320, 600, 0, b""), (320, 600, 0, covered)):
                self.assertFalse(button(bad, taps))
        frames = mock.Mock(last=first, closed=False)
        record = mock.Mock(return_value={"taps": 0})
        active = mock.Mock(return_value=True)
        with mock.patch.dict(ready.__globals__, foreground=active,
                             processes=lambda _: {"Runner"}, probe_record=record):
            self.assertFalse(ready(None, frames, None, 1, 0))
            for invalid in (False, 1, "true"):
                record.return_value = {"taps": 0, "interactive": invalid}
                self.assertFalse(ready(None, frames, None, 1, 0))
            record.return_value = {"taps": 0, "interactive": True}
            self.assertTrue(ready(None, frames, None, 1, 0))
            record.return_value = {"taps": 1, "interactive": True}
            self.assertFalse(ready(None, frames, None, 1, 0))
            self.assertFalse(ready(None, frames, None, 1, 1))
            frames.last = second
            self.assertTrue(ready(None, frames, None, 1, 1))
            active.return_value = False
            self.assertFalse(ready(None, frames, None, 1, 1))
            active.return_value = True
            frames.closed = True
            self.assertFalse(ready(None, frames, None, 1, 1))

    def test_camera_issue_markers_discard_private_text_and_unknown_codes(self):
        with tempfile.TemporaryDirectory() as folder:
            doc = Path(folder)
            report = check["capture_issues"]
            (doc / "CameraProbe-error").write_bytes(b"av -11815")
            (doc / "CameraProbe-underlying").write_bytes(b"os -12780")
            (doc / "CameraProbe-interrupted").write_bytes(b"3")
            (doc / "CameraProbe-dataError").write_bytes(b"av -11800")
            (doc / "CameraProbe-dataUnderlying").write_bytes(b"os -12787")
            self.assertEqual(list(report(doc)), [("error", "av -11815"), ("underlying", "os -12780"),
                                                 ("interrupted", "3"), ("dataError", "av -11800"),
                                                 ("dataUnderlying", "os -12787")])
            for invalid in (b"private", b"av -2 trailing", b"posix -2147483649", b"unknown 3",
                            b"os 2147483648", b"av 0\n", b"av " + b"5" * 200):
                for path in doc.iterdir():
                    path.write_bytes(invalid)
                self.assertEqual(list(report(doc)), [])

    def test_data_only_retry_requires_authorized_uninterrupted_synthetic_startup_failure(self):
        compare = check["compare_capture"]
        flags = dict(allowed="+", configuration="+", foreground="+", enabled="+", frames="?",
                     background="?", interruption="-")
        codes = dict(error="av -11800", underlying="os -12787")
        self.assertTrue(compare(flags.get, codes))
        self.assertTrue(compare(flags.get, dict(codes, underlying="os -12780")))
        self.assertFalse(compare(flags.get, dict(codes, underlying="os -12781")))
        for name in flags:
            for value in "+-?":
                if value != flags[name]:
                    self.assertFalse(compare({**flags, name: value}.get, codes))
        for invalid in ({}, {"error": "av -11800"}, dict(codes, underlying="av -12787"),
                        dict(codes, interrupted="1"), dict(codes, dataError="av -11800")):
            self.assertFalse(compare(flags.get, invalid))

    def test_camera_service_signals_are_fixed_labels(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "events"
            path.write_bytes(b"ikernel: write fd 1: AVFoundationErrorDomain\n"
                             b"ikernel: write fd 2: FigCaptureSession Cannot Start: private value\n"
                             b"ikernel: write fd 2: FigCaptureSource SetProperty private value err=-12787\n"
                             b"NSOSStatusErrorDomain Code=-12787 secret\n" +
                             b"x" * 1800 + b"FigCaptureDevice forbidden\n")
            self.assertEqual(check["camera_error_signals"](path),
                             [("-12787 mentions SetProperty", 1), ("-12787 mentions Source", 1),
                              ("FigCaptureSession", 1), ("FigCaptureSource", 1), ("NSOSStatusErrorDomain", 1),
                              ("cannot start", 1), ("startup OSStatus -12787", 2)])

    def test_camera_state_reports_never_include_event_data(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "events"
            path.write_bytes(b"camera-provider create 0\n" * 2 + b"camera-provider open: private\n" +
                             b"x" * 1800 + b"camera-provider open: hidden\n" +
                             b"camera-provider private value\ncamera-provider pending video handler=0 pool=1\n")
            self.assertEqual(check["camera_events"](path), [("create", 2), ("open", 1), ("pending video", 1)])
            report = check["camera_stages"]
            self.assertEqual(report(path), ["unavailable"])
            path.write_bytes(b"-" * len(check["CAPTURE_STAGES"]))
            self.assertEqual(report(path), ["no-marker"])
            path.write_bytes(b"++++++---" + b"-" * 16)
            self.assertEqual(report(path),
                             ["loaded", "factory", "made-device", "configured", "requested", "missing-outputs"])
            path.write_bytes(b"++++--+-+" + b"-" * 16)
            self.assertEqual(report(path)[-1], "first-frame")
            path.write_bytes(b"-" * 9 + b"-++++++++-++----")
            self.assertEqual(report(path), ["clock", "stream-array", "read-stream", "stream-properties",
                                            "formats", "made-format", "write-stream", "chose-format",
                                            "invalidated-stream", "invalidated-device"])
            path.write_bytes(b"-" * 21 + b"++++")
            self.assertEqual(report(path), ["unsupported-stream-property", "unsupported-device-property",
                                            "frame-rate", "lens-properties"])
            path.write_bytes(b"---unknown")
            self.assertEqual(report(path), ["unavailable"])

    def test_service_exits_ignore_unknown_services_and_union_termination_counts(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "ikernel.log"
            event = ("ikernel: pid 20 (/System/Library/private/PhotosFileProvider.appex/PhotosFileProvider, "
                     "host 5) ended by pid 1 (launchd): signal 9\n")
            path.write_text(event * 3 + event.replace("PhotosFileProvider", "private") +
                            event.replace("launchd", "user") + "x" * 1600 + event +
                            event.replace("PhotosFileProvider", "fairplayd.H2") +
                            "ikernel: jetsam: pid 3 (/usr/libexec/accountsd, host 15) idle-exit after 240 s clean\n" +
                            event.replace("PhotosFileProvider", "com.apple.DocumentManager.Service")
                            .replace("launchd", "runningboardd"))
            self.assertEqual(check["service_exits"](path), [
                (("PhotosFileProvider", "launchd kill"), 3), (("accountsd", "idle"), 1),
                (("com.apple.DocumentManager.Service", "runningboardd kill"), 1), (("fairplayd.H2", "launchd kill"), 1)])

    def test_startup_faults_are_separate_from_launchd_shutdown(self):
        with tempfile.TemporaryDirectory() as temp:
            events = Path(temp) / "events"
            events.write_text(
                "ikernel: app exit (pid 35 /System/Library/CoreServices/SpringBoard.app/SpringBoard) status 0xb\n"
                "ikernel: app exit (pid 43 /usr/libexec/backboardd) status 0x6\n"
                "ikernel: pid 46 (/usr/libexec/backboardd, host 81) ended without notice: host signal 11\n"
                "ikernel: pid 47 (/usr/libexec/backboardd, host 82) ended without notice: host signal 11\n"
                "ikernel: pid 48 (/usr/libexec/backboardd, host 83) ended without notice: host signal 9\n"
                "ikernel: pid 37 (/usr/libexec/powerd, host 43) ended by pid 1 (launchd): signal 9\n"
                "ikernel: app exit (pid 38 /usr/libexec/runningboardd) status 0x6 private text\n"
                "ikernel: app exit (pid 39 /usr/libexec/other) status 0xb\n")
            expected = [
                (("SpringBoard", "guest signal 11"), 1), (("backboardd", "guest signal 6"), 1),
                (("backboardd", "host signal 11"), 2), (("backboardd", "host signal 9"), 1),
                (("powerd", "launchd kill"), 1)]
            self.assertEqual(check["service_exits"](events), expected)
            # Full boots pass the kernel even for signals without a trace.
            self.assertEqual(check["service_exits"](events, Path(temp) / "ikernel"), expected)

    def test_display_host_fault_only_reports_checked_in_kernel_locations(self):
        with tempfile.TemporaryDirectory() as temp:
            events = Path(temp) / "events"
            fault = ("ikernel: host fault signal 11 pc 0x4567 lr 0x9184 addr 0x1234 (/usr/libexec/backboardd)\n"
                     "  host frame 0 0x9234\n  host frame 1 0x9354\n  host frame 2 0x9444\n")
            events.write_text(fault * 2 + fault.replace("backboardd", "private") +
                              "ikernel: host fault signal 11 pc 0x1 lr 0 addr 0 (/usr/libexec/backboardd) text\n")
            binary = Path(temp) / "ikernel"
            sources = (b"/private/lib/some.cpp:234\n/build/kernel/iokit.cpp:6514\n"
                       b"/build/kernel/private.cpp:991\n/build/kernel/log.cpp:12 secret\n"
                       b"/build/kernel/ipc.cpp:813 (discriminator 1)\n")
            with mock.patch("subprocess.run") as run:
                run.return_value.stdout = sources
                self.assertEqual(check["service_exits"](events, binary), [
                    (("backboardd", "kernel fault via iokit.cpp:6514"), 2),
                    (("backboardd", "kernel fault via ipc.cpp:813"), 2)])
                run.assert_called_once()
                self.assertEqual(run.call_args.args[0][:3], ["addr2line", "-e", binary])
                self.assertEqual(run.call_args.args[0][3:], ["0x4567", "0x9180", "0x9230", "0x9350", "0x9440"])
            with mock.patch("subprocess.run", side_effect=FileNotFoundError):
                self.assertEqual(check["service_exits"](events, binary), [])

    def test_browser_exit_reasons_never_include_addresses(self):
        with tempfile.TemporaryDirectory() as temp:
            events = Path(temp) / "events"
            events.write_text(
                "ikernel: app exit (pid 43 /Applications/AppStore.app/AppStore) status 0\n"
                "ikernel: app exit (pid 54 /Applications/Other.app/Other) status 0x6\n"
                "ikernel: app exit (pid 81 /private/preboot/Cryptexes/App/System/Applications/"
                "MobileSafari.app/MobileSafari) status 0xb\n"
                "ikernel: app exit (pid 21 /Applications/MobileSafari.app/MobileSafari) status 0x100\n"
                "ikernel: app exit (pid 89 /Applications/Camera.app/Camera) status 0x6 private\n"
                "ikernel: pid 44 (/private/preboot/Cryptexes/App/System/Applications/MobileSafari.app/MobileSafari, "
                "host 45) ended by pid 42 (runningboardd): signal 9\n"
                "ikernel: pid 24 (/System/Library/Private/com.apple.WebKit.WebContent, host 32) "
                "ended without notice: host signal 11 private\n"
                "ikernel: pid 19 (/Applications/MobileSafari.app/MobileSafari, host 25) "
                "ended without notice: exit status 3 private\n")
            self.assertEqual(check["service_exits"](events), [
                (("AppStore", "clean exit"), 1), (("MobileSafari", "guest nonzero exit"), 1),
                (("MobileSafari", "guest signal 11"), 1),
                (("MobileSafari", "host exit"), 1), (("MobileSafari", "runningboardd kill"), 1),
                (("com.apple.WebKit.WebContent", "host signal"), 1)])

    def test_settings_exit_summary_never_reports_guest_text(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "events"
            app = "/Applications/Preferences.app/Preferences"
            pid = f"pid 42 ({app}, host 301)"
            lines = [
                f"ikernel: {pid} ended by pid 15 (runningboardd): signal 9",
                f"ikernel: {pid} ended by pid 12 (private text): signal 6",
                f"ikernel: {pid} ended without notice: host signal 9",
                f"ikernel: app exit (pid 42 {app}) status 0x100",
                f"ikernel: jetsam: {pid} shed suspended app at memory level 3 (details)",
                f"ikernel: {pid} ended without notice: exit status 19 private text",
                "y" * 1600 + f"ikernel: {pid} ended without notice: exit status 42",
                "x" * (512 * 1024),
            ]
            log.write_text("\n".join(lines) + "\n")
            self.assertEqual(check["settings_events"](log), [
                "guest other signal 6", "guest runningboardd signal 9", "host signal 9", "memory pressure",
                "wait status 256"])

    def test_stereo_calibration_and_corrupt_pcm(self):
        signal = check["audio_signal"]
        # 997 cycles repeat after exactly one second at 48 kHz.
        wave = [math.sin(2 * math.pi * 997 * i / 48000) for i in range(48000)]
        pcm16 = b"".join(struct.pack("<hh", round(.18 * 32768 * x), round(-.09 * 32768 * x)) for x in wave)
        pcm32 = b"".join(struct.pack("<ff", .18 * x, -.09 * x) for x in wave)
        for bits, pcm in ((16, pcm16), (32, pcm32)):
            self.assertTrue(signal(2 * pcm, bits).startswith("ok  2.000 s  997.0 Hz"))
            size = bits // 4
            padding = bytes(720 * size)
            self.assertIn("0 irregular cycles  0 silent intervals", signal(padding + pcm * 2 + padding, bits))
            # The first sample of pcm is a simultaneous zero crossing.
            middle = signal(pcm + bytes(95 * size) + pcm, bits)
            self.assertIn("1 silent intervals  longest 2.00 ms", middle)
            self.assertIn("0 silent intervals", signal(pcm + bytes(94 * size) + pcm, bits))
            right = struct.pack("<hh", 0, 32) if bits == 16 else struct.pack("<ff", 0, .001)
            distorted = signal(pcm + right * 192 + pcm, bits)
            self.assertIn("1 irregular cycles  0 silent intervals", distorted)
            balance = check["calibration_balance"](pcm, bits)
            self.assertRegex(balance, r"^R gain error [+-]0.0 dB  phase error 0.0 degrees$")
            self.assertTrue(signal(pcm, bits).startswith("unexpected"))
            self.assertTrue(signal(pcm + bytes(4096) + pcm, bits).startswith("unexpected"))
            self.assertEqual(signal(pcm[1:], bits), "invalid")
        self.assertTrue(signal(b"".join(struct.pack("<ff", x, x) for x in wave) * 2, 32).startswith("unexpected"))
        self.assertEqual(signal(bytes(80000), 16), "silent or too short")
        self.assertEqual(signal(struct.pack("<ff", 0, math.nan), 32), "invalid")
        self.assertEqual(signal(bytes(6), 24), "invalid")
        balance = check["calibration_balance"]
        same = b"".join(struct.pack("<ff", x, x) for x in wave)
        self.assertEqual(balance(same, 32), "R gain error +6.0 dB  phase error 180.0 degrees")
        quiet = b"".join(struct.pack("<ff", x * .002, -x * .0005) for x in wave)
        self.assertEqual(balance(quiet, 32), "R gain error -6.0 dB  phase error 0.0 degrees")
        self.assertEqual(balance(quiet[1:], 32), "unavailable")
        self.assertEqual(balance(bytes(len(quiet)), 32), "missing channel")
        self.assertEqual(balance(struct.pack("<ff", 0, math.inf) + quiet[8:], 32), "unavailable")
        with tempfile.TemporaryDirectory() as temp:
            address = Path(temp) / "audio"
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as server:
                server.bind(str(address))
                server.listen(1)
                def play():
                    with server.accept()[0] as sink:
                        header = struct.pack("<4I", check["panel"].AUDIO, 48000, 2, 32)
                        sink.sendall(header[:13])
                        sink.sendall(header[13:] + pcm32 + pcm32)
                sender = threading.Thread(target=play, daemon=True)
                sender.start()
                audio = check["speaker"](address)
                self.assertTrue(audio.startswith("ok  2.000 s"))
                self.assertTrue(audio.endswith("96000 frames"))
                sender.join(2)
                self.assertFalse(sender.is_alive())

    def test_stereo_separation_after_speaker_processing(self):
        layout = check["stereo_layout"]
        def synth(mix, bits=32):
            pcm = bytearray()
            for i in range(48000):
                l, r = (math.sin(2 * math.pi * hz * i / 48000) * .18 for hz in (997, 1499))
                x, y = mix(l, r)
                if bits == 32:
                    pcm.extend(struct.pack("<ff", x, y))
                else:
                    pcm.extend(struct.pack("<hh", int(x * 32768), int(y * 32768)))
            return pcm
        separate = synth(lambda l, r: (l, r))
        self.assertTrue(layout(separate, 32).startswith("separated"))
        self.assertTrue(layout(synth(lambda l, r: (r, l), 16), 16).startswith("reversed"))
        self.assertTrue(layout(synth(lambda l, r: (l + r, l + r)), 32).startswith("equal levels"))
        self.assertTrue(layout(synth(lambda l, r: (l + r / 2, r + l / 2)), 32).startswith("mixed"))
        self.assertEqual(layout(synth(lambda l, r: (l, 0)), 32), "missing tone")
        self.assertEqual(layout(separate[:1000], 32), "unavailable")
        self.assertEqual(layout(struct.pack("<ff", math.inf, 0) + separate[8:], 32), "invalid")
        first = synth(lambda l, r: (l, -.5 * l)) * 2
        report = check["calibration_result"](bytes(8000) + first + bytes(24000 * 8) + separate * 2, 32)
        self.assertTrue(report.startswith("ok  2.000 s  997.0 Hz"))
        self.assertIn("independent tones separated", report)
        quiet = synth(lambda l, r: (l / 30, -l / 60)) * 2
        second = synth(lambda l, r: (l / 30, r / 30)) * 2
        report = check["calibration_result"](bytes(48000 * 8) + quiet + bytes(24000 * 8) + second, 32)
        self.assertTrue(report.startswith("low level  L peak -44.4 dBFS  ok  2.000 s  997.0 Hz"), report)
        self.assertIn("independent tones separated", report)
        self.assertTrue(check["calibration_result"](bytes(80000), 32).startswith("silent or too short"))
        self.assertTrue(check["calibration_result"](struct.pack("<ff", 0, math.nan), 32).startswith("invalid"))

    def test_audio_record_must_be_local_and_known(self):
        with tempfile.TemporaryDirectory() as temp:
            mobile = Path(temp)
            doc = mobile / "Containers/Data/Application/probe/Documents"
            doc.mkdir(parents=True)
            status = doc / "AudioProbe.txt"
            stage = check["audio_stage"]
            status.write_bytes(b"finished")
            self.assertEqual(stage(mobile), "unavailable")
            (doc / "LaunchTrials.json").touch()
            self.assertEqual(stage(mobile), "finished")
            (doc / "AudioMix.txt").write_bytes(b"preserved")
            self.assertEqual(stage(mobile, mixer=True), "preserved")
            self.assertEqual(stage(mobile, mixer=True, number=2), "unavailable")
            (doc / "AudioMix-2.txt").write_bytes(b"changed")
            self.assertEqual(stage(mobile, mixer=True, number=2), "changed")
            self.assertEqual(stage(mobile, mixer=True, number=3), "unavailable")
            self.assertEqual(stage(mobile, mixer=True, number=0), "unavailable")
            (doc / "AudioRoute-3.txt").write_bytes(b"speaker")
            self.assertEqual(check["audio_route"](mobile, 3), "speaker")
            self.assertEqual(check["audio_route"](mobile, 2), "unavailable")
            preference = check["audio_buffer_request"]
            (doc / "AudioBuffer-2.txt").write_bytes(b"automatic")
            self.assertEqual(preference(mobile, 2), "automatic")
            for value, result in ((b"accepted", "accepted"), (b"rejected", "rejected"),
                                  (b"automatic", "unavailable"), (b"accepted private", "unavailable")):
                (doc / "AudioBuffer-3.txt").write_bytes(value)
                self.assertEqual(preference(mobile, 3), "256 frames at 48 kHz " + result)
            timing = check["audio_timing"]
            metrics = doc / "AudioTiming-2.txt"
            metrics.write_bytes(b"73 48000 512 8")
            self.assertEqual(timing(mobile, 2), "volume 73%  48000 Hz  I/O 512 frames  reported latency 8 ms")
            self.assertEqual(timing(mobile, 1), "unavailable")
            for invalid in (b"73 48000 512 8\n", b"73 48000 512 8 private", b"101 48000 512 8",
                            b"80 0 512 8", b"80 48000 0 8", b"80 48000 512 1001", b"private"):
                metrics.write_bytes(invalid)
                self.assertEqual(timing(mobile, 2), "unavailable")
            (doc / "AudioMix.txt").write_bytes(b"changed\nprivate")
            self.assertEqual(stage(mobile, mixer=True), "unavailable")
            route = check["audio_route"]
            for value in ("speaker", "headphones", "line", "usb", "none", "receiver"):
                (doc / "AudioRoute.txt").write_text(value)
                self.assertEqual(route(mobile), value)
            (doc / "AudioRoute.txt").write_bytes(b"headphones\nprivate")
            self.assertEqual(route(mobile), "unavailable")
            for sample in (b"file\nsecret", b"playing ", b"unknown", b"finished" + bytes(100)):
                status.write_bytes(sample)
                self.assertEqual(stage(mobile), "unavailable")

    def test_no_raw_input_in_output(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            self.assertEqual(check["report"](b"V++-R+DH+++-++++"), "++-R+DH+++-++++")
            for invalid in (b"B", b"secret!!", b"A+++????", b"V++-++\xff++++-++++", b"V++-R+DH+++-++++excess",
                            b"V++-R+DH+++-+++H", b"V++-R+DH?++-++++", b"V++-R+DH+C+-++++"):
                with self.assertRaises(RuntimeError):
                    check["report"](invalid)
        self.assertIn("App Store registration  ok", output.getvalue())
        self.assertIn("account.apple.com  redirect", output.getvalue())
        self.assertNotIn("secret", output.getvalue())
        self.assertNotIn("excess", output.getvalue())

    def test_fixed_actions(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "quick-actions.fifo"
            path.write_bytes(b"regular")
            with self.assertRaises(RuntimeError):
                check["command"](path.parent, b"K")
            self.assertEqual(path.read_bytes(), b"regular")
            path.unlink()
            os.mkfifo(path, 0o600)
            with open(path, "rb", buffering=0, opener=lambda p, flags: os.open(p, flags | os.O_NONBLOCK)) as reader:
                for value in (b"K", b"Y", b"Z", b"P", b"I", b"T", b"U", b"M", b"H", b"O"):
                    check["command"](path.parent, value)
                    self.assertEqual(reader.read(1), value)
                check["command"](path.parent, b"G")
                self.assertEqual(reader.read(24), b"[s408709785]")
                for invalid in (b"", b"A", b"PI", b"L", b"[s1]"):
                    with self.assertRaises(ValueError):
                        check["command"](path.parent, invalid)

    def test_foreground_and_record_are_exact(self):
        with tempfile.TemporaryDirectory() as temp:
            kernel = Path(temp) / "ikernel"
            front = Path(temp) / "root/private/var/idroid/session-front"
            front.parent.mkdir(parents=True)
            self.assertFalse(check["foreground"](kernel, b"L"))
            front.write_bytes(b"Load")
            self.assertFalse(check["foreground"](kernel, b"L"))
            front.write_bytes(b"L")
            self.assertTrue(check["foreground"](kernel, b"L"))
            mobile = Path(temp) / "root/private/var/mobile"
            record = mobile / "Containers/Data/Application/sample/Documents/LaunchTrials.json"
            record.parent.mkdir(parents=True)
            for invalid in ("[", "null", "[]", "[{}]", '[{"build":2}]', " " * 4096 + '[{"build":1}]'):
                record.write_text(invalid)
                self.assertEqual(check["probe_record"](mobile), {})
            record.write_text('[{"build":1,"taps":1}]')
            self.assertEqual(check["probe_record"](mobile)["taps"], 1)

    def test_labels_only(self):
        flags = check["screen_flags"]
        self.assertEqual(flags(b"P", "Apple Account\nSign In Manually\nuser@example.org"),
                         ("account", "sign-in", "sign-in-choices"))
        self.assertEqual(flags(b"P", "Apple Account\nEmail or Phone Number"), ("account", "sign-in", "identifier-form"))
        self.assertEqual(flags(b"P", "Apple Account\nUse Another Apple Device\nEmail or Phone Number"),
                         ("account", "sign-in", "sign-in-choices"))
        self.assertEqual(flags(b"P", "Settings\nApple Account\nSign In\nAirplane Mode\nWi-Fi"),
                         ("account", "sign-in", "settings-list"))
        self.assertEqual(flags(b"U", "Create your Apple Account\nFirst Name"), ("account", "sign-up-form"))
        self.assertEqual(flags(b"H", "Apple Account\nSign In"), ("account", "sign-in", "account-web-sign-in"))
        self.assertEqual(flags(b"O", "iCloud Sign In"), ("sign-in", "icloud-sign-in"))
        self.assertEqual(flags(b"O", "iCloud Your browser is not supported"), ("icloud-text", "browser-error"))
        self.assertIn("account-creation-link", flags(b"P", "Don't have an Apple Account?"))
        self.assertEqual(flags(b"O", "Safari icloud.com"), ("safari-text",))
        self.assertNotIn("icloud-sign-in", flags(b"O", "Safari icloud.com Sign in"))
        self.assertEqual(flags(b"I", "Cannot Connect. Retry"), ("connection-error", "retry"))
        self.assertEqual(flags(b"T", "TestFlight\nGet\nRatings\nSecret info"),
                         ("testflight-title", "get-button-text", "product-details"))
        self.assertEqual(flags(b"T", "Today Games Apps Arcade Search"), ("store-tabs",))
        self.assertEqual(flags(b"G", "GarageBand Get Preview"), ("garageband-title", "get-button-text", "product-details"))
        self.assertEqual(flags(b"G", "TestFlight Ratings"), ("testflight-title", "product-details"))
        self.assertEqual(flags(b"M", "Account\nSign In\nApple Account"), ("sign-in", "store-account"))
        self.assertEqual(flags(b"M", "Account\nPurchase History"), ("store-account",))
        self.assertEqual(flags(b"M", "Account"), ())
        self.assertEqual(flags(b"I", "GETTING a game"), ())
        self.assertEqual(flags(b"I", "Welcome to the App Store\nContinue"),
                         ("continue-text", "welcome-text", "store-text", "store-intro"))
        self.assertEqual(flags(b"I", "Personalized Ads"), ("privacy-prompt",))
        self.assertEqual(check["panel_flags"](b"I", (1, 1, 0, b"x")), ("invalid-frame",))

    def test_only_known_local_probe_results(self):
        with tempfile.TemporaryDirectory() as temp:
            mobile = Path(temp)
            doc = mobile / "Containers/Data/Application/probe/Documents"
            doc.mkdir(parents=True)
            report = doc / "StoreProbe.json"
            report.write_text('{"local":"ok","storefront":"available","product":"loaded","presented":true,'
                              '"garage":"SKErrorDomain 1"}')
            observe = check["store_observation"]
            waiting = ("waiting", "waiting", "waiting", False, "waiting")
            self.assertEqual(observe(mobile), waiting)
            (doc / "LaunchTrials.json").touch()
            self.assertEqual(observe(mobile), ("ok", "available", "loaded", True, "SKErrorDomain 1"))
            report.write_text('{"local":"add -50","storefront":"unavailable","product":"NSURLErrorDomain -1001",'
                              '"garage":"loaded"}')
            self.assertEqual(observe(mobile), ("add -50", "unavailable", "NSURLErrorDomain -1001", False, "loaded"))
            for case in ('["lost"]', '{"local":"ok","storefront":"available","product":"unknown secret"}',
                         '{"local":"ok","storefront":"available","product":"loaded","garage":"private"}',
                         '{"local":"ok","storefront":"available","product":"SKErrorDomain 23\\nsecret"}',
                         '{"local":"delete -50","storefront":"private","product":"loaded"}',
                         '{"local":[],"storefront":"waiting","product":"other"}', ' ' * 1025):
                report.write_text(case)
                self.assertEqual(observe(mobile), waiting)

    def test_signed_out_settings_navigation_only(self):
        row = check["settings_row"]
        choices = ("account", "sign-in", "sign-in-choices")
        options = ("account", "sign-in", "settings-list")
        words = [("apple", 200, 201, 123, 30, 90), ("account", 330, 205, 190, 40, 95)]
        manual = [("sign", 220, 600, 80, 30, 95), ("in", 310, 600, 35, 30, 95),
                  ("manually", 355, 600, 200, 30, 95)]
        self.assertEqual(row(options, words, 800, 1600), (.45, .135))
        self.assertEqual(row(("account", "settings-list"), words, 800, 1600), (.45, .135))
        self.assertIsNone(row(("account",), words, 800, 1600))
        self.assertIsNone(row(("account", "sign-in-choices"), manual, 800, 1600))
        self.assertEqual(row(choices, manual, 800, 1600), (387.5 / 800, 615 / 1600))
        copy = [(s, 40, 180, 100, 24, 90) for s in
                "use another apple device enter email or phone number and password".split()]
        self.assertEqual(row(choices, manual + copy, 800, 1600), (387.5 / 800, 615 / 1600))
        with_signup = choices + ("account-creation-link",)
        self.assertEqual(row(with_signup, manual + copy, 800, 1600), (387.5 / 800, 615 / 1600))
        self.assertIsNone(row(with_signup, copy, 800, 1600))
        self.assertIsNone(row(with_signup, manual, 800, 1600))
        self.assertIsNone(row(options + ("account-creation-link",), words + manual + copy, 800, 1600))
        self.assertIsNone(row(choices, manual + copy[-1:], 800, 1600))
        for unknown in (("account", "sign-in"), choices + ("settings-list",), options + ("privacy-prompt",),
                        options + ("continue-text",), options + ("sign-in-error",), options + ("identifier-form",)):
            self.assertIsNone(row(unknown, words + manual, 800, 1600))
        for other in (manual, words * 2, words + [("password", 40, 30, 120, 50, 99)],
                      [words[0], ("account", 330, 203, 190, 40, 79)],
                      [words[0], ("account", 330, 250, 190, 40, 99)]):
            self.assertIsNone(row(options, other, 800, 1600))

    def test_registration_only_opens_a_link_on_the_signed_out_choices(self):
        row, flags = check["settings_row"], check["screen_flags"]
        heading = "Apple Account Use another Apple device Sign in manually with a password"
        words = [(s, 250, 390, 54, 35, 95) for s in heading.lower().split()]
        link = "Don’t have an Apple Account?"
        boxes = [(s, 180 + i * 90, 1240, 84, 34, 93) for i, s in enumerate(link.lower().split())]
        labels = flags(b"P", heading + " " + link)
        self.assertEqual(row(labels, words + boxes, 800, 1600, True), (.5025, 1257/1600))
        for text in ("Continue", "Allow tracking", "Verification failed", "Agree", "Terms of Use",
                     "First name", "Birthday", "Submit", "Confirm", "Next", "Send"):
            self.assertIsNone(row(flags(b"P", heading + " " + link + " " + text),
                                  words + boxes + [(text.lower(), 200, 1100, 180, 30, 99)], 800, 1600, True))
        for bad in (boxes[1:], boxes * 2, [(*boxes[0][:-1], 45), *boxes[1:]],
                    [("create", *boxes[0][1:])], [("create", *boxes[0][1:]), *boxes[2:4]]):
            self.assertIsNone(row(labels, words + bad, 800, 1600, True))
        for wording in ("don't have an account?", "create an apple account", "create a free apple account",
                        "create new apple account", "create apple account"):
            items = [(w, 210 + i * 80, 1200, 76, 38, 93) for i, w in enumerate(wording.split())]
            self.assertIsNotNone(row(flags(b"P", heading + " " + wording), words + items, 800, 1600, True))
            self.assertIsNone(row(labels, words + boxes + items, 800, 1600, True))
            self.assertIsNone(row(labels, items, 800, 1600, True))
        self.assertIsNone(row(labels, boxes, 800, 1600, True))
        form = flags(b"P", "Create Apple Account Name and Birthday First Name Last Name")
        self.assertIn("account-name-form", form)
        self.assertIsNone(row(form, words + boxes, 800, 1600, True))

    def test_registration_diagnostics_use_fixed_categories(self):
        classify = check["registration_barrier"]
        unrelated = [("private-example@example.com",), ("123456",)]
        self.assertIsNone(classify(unrelated))
        for reason, words in (("verification-step", "enter verification code"),
                              ("next-step", "continue"), ("agreement", "terms of use"),
                              ("other-account", "already have an account"),
                              ("billing", "payment"), ("error-alert", "error")):
            self.assertEqual(classify(unrelated + [(word,) for word in words.split()]), reason)

    def test_registration_link_below_an_unrelated_qr_option(self):
        row = check["settings_row"]
        label = "apple account use another apple device sign in manually"
        question = "don't have an apple account?"
        flags = check["screen_flags"](b"P", label + " qr code " + question)
        words = [(s, 110, 300, 74, 38, 99) for s in label.split()]
        qr = [("qr", 230, 566, 45, 30, 96), ("code", 285, 566, 84, 30, 95)]
        link = [(s, 180 + i * 90, 1240, 84, 34, 93) for i, s in enumerate(question.split())]
        self.assertEqual(row(flags, words + qr + link, 800, 1600, True), (.5025, 1257 / 1600))
        for obstacle in (qr[1:], qr * 2, [(*qr[0][:-1], 48), qr[1]],
                         [qr[0], ("code", 285, 815, 84, 30, 99)],
                         [qr[0], ("code", 525, 566, 84, 30, 99)],
                         qr + [("verification", *qr[0][1:])], qr + [("enter", *qr[0][1:])],
                         qr + [("confirm", *qr[0][1:])]):
            self.assertIsNone(row(flags, words + obstacle + link, 800, 1600, True))

    def test_signed_out_registration_requires_a_separate_navigation_question(self):
        choose = check["settings_row"]
        def line(text, y):
            return [(s, 180 + i * 90, y, 84, 30, 96) for i, s in enumerate(text.lower().split())]
        heading = line("Apple Account", 160) + line("Use Another Apple Device", 355)
        nearby = line("Bring iPhone nearby", 422) + line("to sign in and verify", 467)
        manual = line("Sign In Manually", 715) + line("Enter your password", 817)
        question = line("Don't have an Apple Account?", 1240)
        def row(text):
            flags = check["screen_flags"](b"P", " ".join(b[0] for b in text))
            return choose(flags, text, 800, 1600, True)
        self.assertEqual(row(heading + nearby + manual + question), (.5025, 1255/1600))
        identity = line("Bring it nearby", 422) + line("to verify your identity.", 467)
        self.assertEqual(row(heading + identity + manual + question), (.5025, 1255/1600))
        self.assertEqual(row(heading + manual + identity + question), (.5025, 1255/1600))
        self.assertIsNone(row(heading + manual + line("Enter", 415) + identity + question))
        self.assertIsNone(row(heading + manual + line("nearby", 280) + identity[3:] + question))
        for alert in ("verification", "verify", "enter code", "resend", "submit", "confirm", "payment"):
            self.assertIsNone(row(heading + identity + manual + line(alert, 998) + question))
        for body in ("nearby to verify your account", "nearby to verify your number", "verify your identity"):
            self.assertIsNone(row(heading + line(body, 450) + manual + question))
        for alert in ("verification", "verify", "code", "resend", "submit", "confirm", "payment",
                      "allow", "agree", "terms", "error", "enter one-time passcode"):
            self.assertIsNone(row(heading + nearby + manual + line(alert, 998) + question), alert)
        for description in (line("Verify", 455), line("Sign in and verify", 455),
                            line("Bring iPhone nearby", 405) + line("Sign in and verify", 951),
                            line("Enter your details", 396) + nearby):
            self.assertIsNone(row(heading + description + manual + question))
        self.assertIsNone(row(heading + nearby + question))

    def test_another_device_mentioned_twice_and_manual_option_first(self):
        def line(text, top):
            return [(s, 180 + i * 90, top, 84, 30, 96) for i, s in enumerate(text.split())]
        def choose(items):
            flags = check["screen_flags"](b"P", " ".join(b[0] for b in items))
            return check["settings_row"](flags, items, 800, 1600, True)
        manual = line("sign in manually", 290) + line("enter your password", 340)
        device = line("use another apple device", 642) + line("bring another device nearby", 714)
        details = line("to sign in", 755) + line("verify your identity.", 811)
        link = line("don't have an apple account?", 1240)
        sheet = manual + device + details
        self.assertEqual(choose(sheet + link), (.5025, 1255/1600))
        self.assertIsNone(choose(sheet))
        self.assertIsNone(choose(manual + device + line("verify your identity", 812) + link))
        for obstacle in ("enter verification code", "resend", "payment", "confirmation code", "next",
                         "verify", "submit", "type", "confirm", "passcode", "error", "allow"):
            self.assertIsNone(choose(sheet + line(obstacle, 950) + link), obstacle)

    def test_question_above_sign_in_methods_requires_both_descriptions(self):
        def line(text, top):
            return [(s, 180 + i * 90, top, 84, 30, 96) for i, s in enumerate(text.split())]
        def choose(items):
            flags = check["screen_flags"](b"P", " ".join(b[0] for b in items))
            return check["settings_row"](flags, items, 800, 1600, True)
        question = line("don’t have an apple account?", 774)
        device = line("use another apple device", 890)
        nearby = line("bring another apple device nearby", 942) + line("to sign in", 996)
        manual = line("sign in manually", 1120)
        password = line("enter an email and password", 1174)
        identity = line("and verify your identity.", 1230)
        sheet = question + device + nearby + manual + password + identity
        self.assertEqual(choose(sheet), (.5025, 789/1600))
        self.assertEqual(choose(device + manual + question + password + identity + nearby), (.5025, 789/1600))
        for missing in (question, device, nearby, manual, password):
            self.assertIsNone(choose([b for b in sheet if b not in missing]))
        self.assertIsNone(choose(sheet[:-3] + line("verify", 1230)))
        self.assertIsNone(choose(sheet[:-4] + line("verify your identity", 1510)))
        for alert in ("verification code", "confirm", "next", "enter", "password reset", "forgot",
                      "resend", "verify", "approve", "keyboard", "cancel", "ok", "payment", "continue"):
            self.assertIsNone(choose(sheet + line(alert, 1360)), alert)

    def test_registration_question_must_agree_with_isolated_line(self):
        target = check["registration_link"]
        frame = (360, 800, 0, b"\xff" * 360 * 800 * 4)
        text = "don’t have an apple account?"
        words = [(s, 55 + 52 * i, 604, 49, 21, 97) for i, s in enumerate(text.split())]
        uncertain = [(*words[0][:5], 43), *words[1:]]
        crop = [(s, x, 3, w, h, confidence) for s, x, _, w, h, confidence in words]
        self.assertIsNone(target(uncertain, 360, 800))
        recognize = mock.Mock(return_value=((), crop))
        with mock.patch.dict(target.__globals__, {"recognize": recognize}):
            self.assertEqual(target(uncertain, 360, 800, frame), target(words, 360, 800))
            self.assertEqual(recognize.call_args.args[0:3], (b"P", 360, 27))
            overlapping = [(*words[0][:3], 54, *words[0][4:]), *words[1:]]
            self.assertIsNone(target(overlapping, 360, 800))
            self.assertEqual(target(overlapping, 360, 800, frame), target(words, 360, 800))
            self.assertIsNone(target([(*words[0][:3], 62, *words[0][4:]), *words[1:]], 360, 800, frame))
            chevron = [*words[:-1], ("account?›", *words[-1][1:])]
            self.assertEqual(target(chevron, 360, 800), target(words, 360, 800))
            for other in (crop[:-1], [*crop, ("next", *crop[-1][1:])], [(*crop[0][:5], 76), *crop[1:]],
                          [(s, x + 25, y, w, h, v) for s, x, y, w, h, v in crop]):
                recognize.return_value = ((), other)
                self.assertIsNone(target(uncertain, 360, 800, frame))
            recognize.reset_mock()
            for invalid in (uncertain * 2, uncertain[1:], [(*words[0][:5], 0), *words[1:]]):
                self.assertIsNone(target(invalid, 360, 800, frame))
            recognize.assert_not_called()

    def test_registration_result_is_read_only_and_requires_two_matching_readings(self):
        observe = check["observe_account_page"]
        classify = check["registration_page"]
        def page(text):
            return check["screen_flags"](b"P", text), [(w,) for w in text.lower().split()]
        for text, result in (("Name and Birthday", "account-name-form"),
                             ("First Name Last Name", "account-name-form"),
                             ("What is your date of birth?", "birthday"),
                             ("Age Range", "age-range"),
                             ("Apple Account cannot be created at this time", "creation-unavailable"),
                             ("Verification Code", "verification"),
                             ("Cannot Connect", "connection-error"),
                             ("Choose your country or region", "region"), ("unrelated", "unconfirmed")):
            self.assertEqual(classify(*page(text)), result)
        output = io.StringIO()
        frame = (800, 1600, 0, b"next")
        frames = mock.Mock(last=frame, closed=False)
        birthday = page("Name and Birthday private@example.invalid")
        read = mock.Mock(return_value=birthday)
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as tap, \
                mock.patch.dict(observe.__globals__, read_panel=read, foreground=lambda *_: True,
                                processes=lambda _: {"Preferences"}), contextlib.redirect_stdout(output):
            observe(None, frames, frame, registration=True)
            read.assert_not_called()
            read.side_effect = [birthday, page("Age Range")] * 10
            observe(None, frames, None, registration=True)
            self.assertNotIn("result  account-name-form", output.getvalue())
            read.side_effect = None
            observe(None, frames, None, registration=True)
            tap.assert_not_called()
        self.assertIn("result  account-name-form", output.getvalue())
        self.assertNotIn("private", output.getvalue())

    def test_manual_sign_in_observes_delayed_sheet_without_another_tap(self):
        observe = check["observe_screen"]
        choices = ("account", "sign-in", "sign-in-choices")
        manual = [(s, x, 600, w, 30, 95) for s, x, w in (
            ("sign", 220, 80), ("in", 310, 35), ("manually", 355, 200))]
        initial = (800, 1600, 0, b"choices")
        frames = mock.Mock(last=initial, closed=False)
        def touch(_, state, *_args):
            if state == 2:
                frames.last = (800, 1600, 1, b"transition")
        form = (("account", "sign-in", "identifier-form"),
                [("private@example.invalid", 80, 200, 250, 30, 97)])
        read = mock.Mock(side_effect=[(choices, manual)] * 3 + [form, form])
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch", side_effect=touch) as tap, \
                mock.patch.dict(observe.__globals__, read_panel=read, foreground=lambda *_: True,
                                processes=lambda _: {"Preferences"}), contextlib.redirect_stdout(io.StringIO()) as log:
            observe(None, None, None, frames, "Preferences", b"P", b"P")
            self.assertEqual([c.args[1] for c in tap.call_args_list], [0, 2])
        self.assertIn("manual sign-in result  identifier-form", log.getvalue())
        self.assertNotIn("private", log.getvalue())

    def test_registration_link_needs_two_confirmations_before_navigation(self):
        observe = check["observe_screen"]
        text = "Apple Account Use another Apple device Sign in manually Create Apple Account"
        flags = check["screen_flags"](b"P", text)
        labels = [(s, 100, 700, 62, 38, 93) for s in text.lower().split()[:-3]]
        labels += [(s, 283 + i * 80, 1100, 76, 36, 97) for i, s in enumerate(("create", "apple", "account"))]
        frames = mock.Mock(last=(800, 1600, 0, b"fixture"), closed=False)
        mode = []
        def recognize(*args):
            mode.append(args[-1])
            return flags, labels
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as tap, \
                mock.patch.dict(observe.__globals__, {"read_panel": recognize, "foreground": lambda *args: True,
                                                       "processes": lambda *_: {"Preferences"}}), \
                contextlib.redirect_stdout(io.StringIO()):
            observe(None, None, None, frames, "Preferences", b"P", b"P", True)
            self.assertEqual(mode[:2], ["11", "6"])
            self.assertEqual([c.args[1] for c in tap.call_args_list], [0, 2])
            tap.reset_mock()
            def changed(*args):
                frames.last = (*frames.last[:2], frames.last[2] + 1, b"other")
                return flags, labels
            observe.__globals__["read_panel"] = changed
            observe(None, None, None, frames, "Preferences", b"P", b"P", True)
            tap.assert_not_called()

    def test_store_scroll_needs_an_unchanged_informational_feature_list(self):
        scroll, observe = check["store_intro_scroll"], check["observe_screen"]
        frame = (360, 800, 0, b"\xff" * 360 * 800 * 4)
        title = "what's new on the app store purchases notifications"
        flags = check["screen_flags"](b"I", title)
        boxes = [(s, 50, 128, 38, 21, 96) for s in title.split()]
        bottom = ("features", 60, 625, 107, 26, 89)
        self.assertTrue(scroll(flags, boxes + [bottom], frame))
        phrase = [(word, 60, 625, 107, 26, 89) for word in ("get", "notified")]
        self.assertTrue(scroll(flags, boxes + phrase, frame))
        self.assertFalse(scroll(flags, boxes + phrase[:1], frame))
        self.assertFalse(check["informational_copy"](check["intro_words"](boxes + phrase)))
        self.assertFalse(scroll(flags, boxes, frame))
        self.assertFalse(scroll(flags + ("store-tabs",), boxes + [bottom], frame))
        self.assertFalse(scroll(flags, boxes + [bottom], (360, 800, 0, b"")))
        for word in ("continue", "skip", "privacy", "allow", "agree", "payment", "learn more and buy"):
            self.assertFalse(scroll(flags, boxes + [(word, *bottom[1:])], frame))
        frames = mock.Mock(last=frame, closed=False)
        def read(*args):
            return flags, boxes + [bottom]
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as touch, \
                mock.patch.dict(observe.__globals__, {"read_panel": read, "foreground": lambda *args: True,
                                                       "processes": lambda *_: {"AppStore"},
                                                       "store_regions": lambda *_: []}), \
                contextlib.redirect_stdout(io.StringIO()):
            observe(None, None, None, frames, "AppStore", b"I", b"I")
            self.assertEqual([c.args[1] for c in touch.call_args_list], [0] + [1] * 12 + [2])
            touch.reset_mock()
            def moving(*args):
                frames.last = (*frame[:2], frames.last[2] + 1, frame[3])
                return read()
            observe.__globals__["read_panel"] = moving
            observe(None, None, None, frames, "AppStore", b"I", b"I")
            touch.assert_not_called()

    def test_store_description_only_allows_a_title_drag_after_an_unchanged_feature_list(self):
        observe, title = check["observe_screen"], check["sheet_title_check"]
        frame = (360, 800, 0, b"\xff" * 360 * 800 * 4)
        frames = mock.Mock(last=frame, closed=False)
        text = "what's new on the app store purchases notifications today games apps search"
        flags = tuple(f for f in check["screen_flags"](b"I", text) if f != "store-tabs")
        boxes = [(s, 143, 129 if i < 6 else 410, 55, 27, 98) for i, s in enumerate(text.split())]
        boxes.append(("features", 120, 645, 92, 20, 86))
        self.assertEqual(check["store_tab_position"](boxes, *frame[:2]), "feature-description")
        self.assertIsNone(title(flags, boxes, frame)[0])
        self.assertEqual(title(flags, boxes, frame, True)[0], (170.5/360, 142.5/800))
        self.assertIsNone(title(flags, boxes[:10] + boxes[-1:], frame, True)[0])
        for hazard in ("allow", "privacy", "settings", "skip", "buy", "account", "get", "continue"):
            self.assertIsNone(title(flags, boxes + [(hazard, *boxes[1][1:])], frame, True)[0])
        for changed in (False, True):
            def read(action, current, mode="11"):
                if changed and mode == "6" and touch.call_count >= 14:
                    return flags + ("privacy-prompt",), boxes
                return flags, boxes
            with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as touch, \
                    mock.patch.dict(observe.__globals__, read_panel=read, foreground=lambda *args: True,
                                    processes=lambda *_: {"AppStore"}, store_regions=lambda *_: []), \
                    contextlib.redirect_stdout(io.StringIO()):
                observe(None, None, None, frames, "AppStore", b"I", b"I")
                self.assertEqual([c.args[1] for c in touch.call_args_list],
                                 [0] + [1] * 12 + [2] + ([] if changed else [0] + [1] * 18 + [2]))

    def test_store_footer_after_scroll_still_requires_two_matching_readings(self):
        observe = check["observe_screen"]
        page = "what's new on the app store purchases notifications"
        first = check["screen_flags"](b"I", page)
        boxes = [(word, 120, 130, 65, 20, 98) for word in page.split()]
        boxes.append(("features", 60, 566, 77, 18, 91))
        button = ("continue", 138, 680, 84, 20, 96)
        second = first + ("continue-text",)
        frames = mock.Mock(last=(360, 800, 0, bytes(360 * 800 * 4)), closed=False)
        for hazard in (None, "privacy", "agree", "install", "sign in", "allow"):
            labels = boxes + [button]
            alternate = labels if not hazard else labels + [(hazard, 110, 610, 65, 20, 96)]
            read = mock.Mock(side_effect=[(first, boxes)] * 2 + [(second, labels), (second, alternate),
                             (("store-tabs",), [])])
            with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as touch, \
                    mock.patch.dict(observe.__globals__, read_panel=read, foreground=lambda *args: True,
                                    processes=lambda *_: {"AppStore"}, store_regions=lambda *_: []), \
                    contextlib.redirect_stdout(io.StringIO()):
                observe(None, None, None, frames, "AppStore", b"I", b"I")
                self.assertEqual([c.args[1] for c in touch.call_args_list],
                                 [0] + [1] * 12 + [2] + ([] if hazard else [0, 2]))

    def test_store_downward_drag_is_limited_to_an_informational_heading(self):
        observe = check["observe_screen"]
        title = check["store_sheet_heading"]
        frame = (360, 800, 0, b"\xff" * 360 * 800 * 4)
        text = "what's new on the app store purchases notifications today games apps search"
        flags = check["screen_flags"](b"I", text)
        boxes = [(s, 143, 129, 55, 27, 98) for s in text.split()]
        boxes.append(("features", 120, 645, 92, 20, 86))
        self.assertEqual(title(flags, boxes, frame), (170.5/360, 142.5/800))
        high = [boxes[0], ("new", 62, 67, 39, 12, 96), *boxes[2:]]
        self.assertEqual(title(flags, high, frame), (81.5/360, 73/800))
        self.assertEqual(title(flags, high + [("new", 49, 221, 42, 12, 97)], frame), (81.5/360, 73/800))
        self.assertIsNone(title(flags, high + [("new", 49, 95, 42, 12, 97)], frame))
        self.assertIsNone(title(flags, [(*high[0][:-1], 54), *high[1:], ("new", 49, 221, 42, 12, 97)], frame))
        self.assertIsNone(title(flags, [boxes[0], ("new", 62, 19, 39, 12, 96), *boxes[2:]], frame))
        self.assertIsNone(title(flags, [boxes[0], ("new", 62, 67, 39, 8, 96), *boxes[2:]], frame))
        for added in ("privacy", "settings", "sign in", "continue", "allow", "redeem", "get",
                      "payment", "new", "buy", "agree", "next", "done", "offer"):
            self.assertIsNone(title(flags, boxes + [(added, *boxes[1][1:])], frame))
        for extra in ("catalog-text", "product-details", "sign-in", "privacy-prompt", "connection-error"):
            self.assertIsNone(title(flags + (extra,), boxes, frame))
        self.assertIsNone(title(flags, boxes[:1] + [(*boxes[1][:-1], 55)] + boxes[2:], frame))
        frames = mock.Mock(last=frame, closed=False)
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as touch, \
                mock.patch.dict(observe.__globals__, {"read_panel": lambda *args: (flags, boxes),
                    "foreground": lambda *args: True, "processes": lambda *_: {"AppStore"},
                    "store_regions": lambda *_: []}), contextlib.redirect_stdout(io.StringIO()):
            observe(None, None, None, frames, "AppStore", b"I", b"I")
            self.assertEqual([c.args[1] for c in touch.call_args_list],
                             [0] + [1] * 18 + [2] + [0] + [1] * 12 + [2])
            self.assertGreater(touch.call_args_list[19].args[3], touch.call_args_list[0].args[3])
            self.assertLess(touch.call_args.args[3], touch.call_args_list[20].args[3])
            touch.reset_mock()
            observe.__globals__["read_panel"] = lambda *args: (flags + ("privacy-prompt",), boxes)
            check["after_store_drag"](None, None, frames, b"I")
            touch.assert_not_called()
            def changing(*args):
                frames.last = (*frame[:2], frames.last[2] + 1, frame[3])
                return flags, boxes
            observe.__globals__["read_panel"] = changing
            observe(None, None, None, frames, "AppStore", b"I", b"I")
            touch.assert_not_called()

    @mock.patch("time.sleep")
    def test_late_store_welcome_needs_two_stable_reads(self, _):
        observe = check["observe_screen"]
        frames = mock.Mock(closed=False, last=(800, 1600, 0, b"fixture"))
        labels = "what's new on the app store continue"
        flags = check["screen_flags"](b"I", labels)
        boxes = [(w, 340, 150, 120, 35, 90) for w in labels.split()[:-1]]
        welcome = flags, [*boxes, ("continue", 340, 1300, 120, 35, 90)]
        with mock.patch.object(check["panel"], "touch") as tap, mock.patch.dict(observe.__globals__, {
                "foreground": lambda *_: True, "processes": lambda *_: {"AppStore"},
                "welcome_markers": lambda *_: (), "wait_for": lambda *_: False,
                "read_panel": mock.Mock()}), contextlib.redirect_stdout(io.StringIO()):
            for slow, count, reads in (("0", 4, 2), ("1", 11, 2), ("1", 18, 1)):
                read = observe.__globals__["read_panel"]
                read.side_effect = [((), [])] * count + [welcome] * reads + [store_bar()]
                with mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR=slow):
                    observe(None, None, None, frames, "AppStore", b"I", b"I")
                self.assertEqual([c.args[1] for c in tap.call_args_list], [0, 2] if reads == 2 else [])
                tap.reset_mock()

    @mock.patch("time.sleep")
    def test_launch_copy_above_an_incomplete_tab_bar_does_not_end_intro_observation(self, _):
        observe = check["observe_screen"]
        frames = mock.Mock(closed=False, last=(800, 1600, 0, b"fixture"))
        # The first product link can briefly show Today, Apps and a
        # single Search label below them before What's New has appeared.
        partial = [("today", 60, 90, 120, 40, 93), ("apps", 55, 840, 80, 25, 92),
                   ("search", 610, 1450, 74, 24, 97)]
        transient = (("store-tabs", "store-text"), partial)
        labels = "what's new on the app store continue"
        welcome = (check["screen_flags"](b"I", labels),
                   [(w, 340, 150, 120, 35, 90) for w in labels.split()[:-1]] +
                   [("continue", 340, 1300, 120, 35, 90)])
        with mock.patch.object(check["panel"], "touch") as tap, \
                mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR="1"), \
                mock.patch.dict(observe.__globals__, {
                    "foreground": lambda *_: True, "processes": lambda *_: {"AppStore"},
                    "welcome_markers": lambda *_: (), "wait_for": lambda *_: False,
                    "read_panel": mock.Mock(side_effect=[transient, ((), []), welcome, welcome, store_bar()])}), \
                contextlib.redirect_stdout(io.StringIO()):
            observe(None, None, None, frames, "AppStore", b"I", b"I")
            self.assertEqual([c.args[1] for c in tap.call_args_list], [0, 2])

    def test_welcome_disappearing_during_the_animation_wait_gets_no_touch(self):
        observe = check["observe_screen"]
        frames = mock.Mock(closed=False, last=(800, 1600, 0, b"welcome"))
        labels = "what's new on the app store continue"
        boxes = [(w, 340, 150, 120, 35, 90) for w in labels.split()[:-1]]
        welcome = (check["screen_flags"](b"I", labels), boxes + [("continue", 340, 1300, 120, 35, 90)])
        def change(seconds):
            if seconds == 3:
                frames.last = (800, 1600, 0, b"different")
        with mock.patch.object(check["panel"], "touch") as tap, mock.patch("time.sleep", side_effect=change), \
                mock.patch.dict(os.environ, IDROID_STORE_COMPOSITOR="1"), \
                mock.patch.dict(observe.__globals__, {
                    "foreground": lambda *_: True, "processes": lambda *_: {"AppStore"},
                    "welcome_markers": lambda *_: (), "wait_for": lambda *_: False,
                    "store_regions": lambda *_: (),
                    "read_panel": mock.Mock(side_effect=[welcome, welcome, store_bar()])}), \
                contextlib.redirect_stdout(io.StringIO()):
            observe(None, None, None, frames, "AppStore", b"I", b"I")
            self.assertEqual(frames.last[3], b"different")
            tap.assert_not_called()

    def test_store_welcome_is_the_only_store_navigation(self):
        row = check["store_intro_row"]
        labels = "welcome to the app store continue"
        flags = check["screen_flags"](b"I", labels)
        items = [(w, 340, 150, 120, 35, 90) for w in labels.split()[:-1]]
        button = ("continue", 340, 1300, 120, 35, 90)
        self.assertEqual(row(flags, items + [button], 800, 1600), (.5, 1317.5 / 1600))
        news = "what’s new in the app store"
        new_items = [(w, 340, 150, 120, 35, 90) for w in news.split()]
        new_flags = check["screen_flags"](b"I", news)
        self.assertTrue(check["intro_flags"](new_flags, False))
        target = check["store_intro_target"]
        self.assertEqual(target(new_flags, new_items, 800, 1600), (None, "no-button"))
        self.assertEqual(target(flags, items + [button], 800, 1600)[1], "informational")
        self.assertEqual(target(flags, items + [button, ("agree", 100, 310, 70, 35, 90)], 800, 1600),
                         (None, "interactive-text"))
        self.assertNotIn("welcome-text", new_flags)
        self.assertEqual(row(new_flags + ("continue-text",), new_items + [button], 800, 1600), (.5, 1317.5 / 1600))
        on_store = [(w, 340, 150, 120, 35, 90) for w in "what's new on the app store".split()]
        self.assertEqual(row(new_flags + ("continue-text",), on_store + [button], 800, 1600), (.5, 1317.5 / 1600))
        self.assertIsNone(row(new_flags + ("continue-text", "privacy-prompt"), new_items + [button], 800, 1600))
        self.assertIsNone(row(new_flags + ("continue-text",), new_items[1:] + [button], 800, 1600))
        for prompt in ("terms", "agree", "get", "install", "tracking", "subscribe", "allow", "pay",
                       "could not", "cannot connect", "unable to"):
            self.assertIsNone(row(flags, items + [button, (prompt, 200, 510, 40, 30, 90)], 800, 1600))
        for other in (items[1:] + [button], items + [button, button], items + [("continue", 340, 100, 120, 35, 99)],
                      items + [("continue", 340, 1300, 120, 35, 75)]):
            self.assertIsNone(row(flags, other, 800, 1600))
        self.assertIsNone(row(flags + ("privacy-prompt",), items + [button], 800, 1600))

    def test_store_button_needs_legible_label_and_unique_shape(self):
        read = check["welcome_button"]
        blank = b"\xff" * 4 * 360
        blue = b"\x00\x77\xff\xff" * 360
        frame = blank * 630 + blue * 55 + blank * 115
        valid = ("continue", 50, 15, 80, 25, 94)
        with mock.patch.dict(read.__globals__, {"recognize": mock.Mock()}) as env:
            ocr = env["recognize"]
            self.assertIsNone(read(b"I", 360, 800, blank * 800))
            self.assertIsNone(read(b"I", 360, 800, frame[:-1]))
            self.assertIsNone(read(b"I", 360, 800, frame[:4 * 360 * 700] + blue * 55 + blank * 45))
            ocr.assert_not_called()
            for words in ([], [valid, valid], [(*valid[:5], 70)], [("allow", *valid[1:])],
                          [("continue", 3, 0, 15, 5, 99)]):
                ocr.return_value = (("continue-text",), words)
                self.assertIsNone(read(b"I", 360, 800, frame))
            ocr.return_value = (("continue-text",), [valid])
            self.assertEqual(read(b"I", 360, 800, frame), ("continue", 140, 645, 80, 25, 94))

    def test_welcome_requires_one_legible_button_and_reports_no_ocr_text(self):
        read = check["welcome_button"]
        blank = b"\xff" * 4 * 360
        blue = bytearray(b"\x00\x77\xff\xff" * 360)
        blue[90 * 4:91 * 4] = b"\xff" * 4
        frame = blank * 630 + bytes(blue) * 55 + blank * 115
        valid = ("continue", 50, 15, 80, 25, 94)
        word = (("continue-text",), [valid])
        with mock.patch.dict(read.__globals__, {"recognize": mock.Mock()}) as env:
            ocr = env["recognize"]
            ocr.side_effect = [((), []), word]
            self.assertEqual(read(b"I", 360, 800, frame), ("continue", 140, 645, 80, 25, 94))
            self.assertEqual(ocr.call_count, 2)
            ocr.side_effect = [((), [("agree", *valid[1:])]), word]
            self.assertIsNone(read(b"I", 360, 800, frame))
            self.assertEqual(ocr.call_count, 3)
        labels = [(s,) for s in "what's new in the app store learn more private-example@example.com".split()]
        self.assertEqual(list(check["welcome_markers"]((360, 800, 0, frame), labels)),
                         ["intro-heading", "one-blue-button", "learn-more-text", "what-s-new-in-text"])
        labels += [(s,) for s in "request could not be completed ok private text".split()]
        self.assertEqual(list(check["welcome_markers"]((360, 800, 0, frame), labels)),
                         ["intro-heading", "one-blue-button", "learn-more-text", "could-not-text",
                          "could-not-be-completed-text", "request-text", "ok-text", "what-s-new-in-text"])

    def test_error_layout_checks_row_and_column_and_only_emits_fixed_markers(self):
        layout = check["store_error_layout"]
        frame = (360, 800, 0, b"\0" * (360 * 800 * 4))
        one = ("could", 82, 433, 33, 13, 92)
        two = ("not", 120, 433, 20, 13, 86)
        ocr = mock.Mock(return_value=((), [(w,) for w in "could not connect to private.example".split()]))
        with mock.patch.dict(layout.__globals__, recognize=ocr):
            self.assertEqual(layout(frame, [one, two, one, two]), ("ambiguous-phrase",))
            self.assertEqual(layout(frame, [one, ("not", 120, 455, 20, 13, 86)]),
                             ("high-confidence", "separate-rows"))
            self.assertEqual(layout(frame, [one, ("not", 280, 433, 20, 13, 61)]),
                             ("low-confidence", "separate-columns"))
            ocr.assert_not_called()
            self.assertEqual(layout(frame, [one, two]), ("high-confidence", "same-line", "body", "small",
                                                        "could-not", "connect"))
            self.assertEqual(ocr.call_args.args[:3], (b"I", 360, 21))
            self.assertEqual(ocr.call_args.args[-1], "7")
            wrapped = [one, two, ("load", 42, 456, 22, 13, 85), ("account", 90, 456, 32, 13, 71),
                       ("private", 135, 456, 45, 13, 95), ("network", 66, 566, 61, 13, 90)]
            self.assertEqual(layout(frame, wrapped), ("high-confidence", "same-line", "body", "small",
                                                       "could-not", "connect", "near-load"))
            self.assertEqual(check["iphone_store"].barrier((), [one, two]), "error")

    def test_store_footer_needs_two_clear_consistent_labels_without_consent_or_adjacent_text(self):
        read = check["footer_continue"]
        pixels = b"\xff" * (360 * 800 * 4)
        first = ("continue", 97, 180, 80, 15, 96)
        second = ("continue", 65, 180, 80, 15, 97)
        flags = ("continue-text",)
        with mock.patch.dict(read.__globals__, {"recognize": mock.Mock()}) as env:
            ocr = env["recognize"]
            ocr.side_effect = [(flags, [first]), (flags, [second])]
            self.assertEqual(read(360, 800, pixels), ("continue", 140, 668, 80, 15, 97))
            for invalid in (((), []), (flags, [second, second]), (flags, [second, ("install", 5, 112, 56, 26, 99)]),
                            (flags, [second, ("to", 25, 180, 20, 12, 98)]), (flags, [(*second[:5], 88)]),
                            (flags, [("continue", 65, 155, 80, 15, 98)])):
                ocr.side_effect = [(flags, [first]), invalid]
                self.assertIsNone(read(360, 800, pixels))
        for interactive in ("by continuing", "allow", "subscribe", "share my", "opt in", "enable", "get"):
            self.assertFalse(check["informational_copy"](" what s new on the app store " + interactive + " "))

    def test_store_regions_only_report_known_markers_and_never_produce_taps(self):
        regions = check["store_regions"]
        frame = (360, 800, 0, b"\x28\x72\xf0\xff" * 360 * 800)
        self.assertEqual(list(regions(None)), [])
        self.assertEqual(list(regions((360, 800, 0, b"short"))), [])
        def read(action, width, height, crop, mode):
            self.assertEqual((action, width, mode), (b"I", 300, "6"))
            self.assertEqual(crop, b"\x28" * width * height)
            return next(results)
        results = iter([
            (("whats-new-text",), [(s,) for s in "what's new in the app store".split()]),
            ((), [("never-print@example.com",), ("937251",)]),
            (("continue-text",), [("continue",), ("privacy",)]),
        ])
        with mock.patch.dict(regions.__globals__, {"recognize": read}), mock.patch.object(check["panel"], "touch") as tap:
            self.assertEqual(list(regions(frame)), [
                ("header", "short", "whats-new-text", "intro-heading"),
                ("body", "short"),
                ("footer", "short", "continue-text", "continue", "privacy"),
            ])
            tap.assert_not_called()

    def test_no_touch_on_unrecognized_screens_or_a_changed_screen(self):
        observe = check["observe_screen"]
        kernel, frames = mock.Mock(), mock.Mock()
        frames.closed = False
        frames.last = (800, 1600, 0, b"frame")
        labels = ("account", "sign-in", "settings-list")
        words = [("apple", 200, 201, 123, 30, 90), ("account", 330, 205, 190, 40, 95)]
        def change(*args):
            frames.last = (800, 1600, frames.last[2] + 1, b"changed")
            return labels, words
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as tap, mock.patch.dict(observe.__globals__, {
                "read_panel": mock.Mock(return_value=(labels, words)), "foreground": lambda *args: True,
                "processes": lambda *args: {"AppStore", "MobileSafari", "Preferences"},
                "wait_for": lambda *args: False}), contextlib.redirect_stdout(io.StringIO()):
            for name, action in (("AppStore", b"I"), ("AppStore", b"T"), ("AppStore", b"M"), ("AppStore", b"G"),
                                 ("MobileSafari", b"U"), ("MobileSafari", b"O"), ("MobileSafari", b"H")):
                observe(None, kernel, None, frames, name, action, action)
            observe.__globals__["read_panel"].side_effect = change
            observe(None, kernel, None, frames, "Preferences", b"P", b"P")
            tap.assert_not_called()

    def test_camera_prompt_has_only_fixed_markers(self):
        flags = check["screen_flags"](b"C", "Allow Camera to access your location? private@example.org")
        self.assertEqual(set(flags), {"allow", "camera", "access", "location"})
        self.assertEqual(check["screen_flags"](b"C", "Video Photo"), ("photo", "video"))

    def test_synthetic_pattern_prompt_requires_a_unique_fixture_and_button(self):
        choose = check["pattern_permission"]
        title = "cameraprobe would like to access the camera view a synthetic camera test pattern"
        labels = [(s, 130, 565, 90, 33, 97) for s in title.split()]
        no = [("don’t", 185, 840, 76, 37, 93), ("allow", 271, 840, 81, 35, 96)]
        yes = ("allow", 501, 841, 76, 36, 99)
        self.assertEqual(choose(labels + no + [yes], 800, 1600), (539/800, 859/1600))
        for app in ("“cameraprobe”", "camera probe"):
            title = f"allow {app} to access your camera? view a synthetic camera test pattern"
            heading = [(s, 130, 565, 90, 33, 97) for s in title.split()]
            self.assertEqual(choose(heading + no + [yes], 800, 1600), (539/800, 859/1600))
            self.assertIsNone(choose(heading + no, 800, 1600))
            self.assertIsNone(choose(heading + no + [yes, yes], 800, 1600))
            self.assertIsNone(choose([*heading, ("allow", *heading[0][1:]), *no, yes], 800, 1600))
            self.assertIsNone(choose([*heading, ("location", *heading[0][1:]), *no, yes], 800, 1600))
        stacked = [("don't", 320, 905, 75, 35, 96), ("allow", 405, 905, 75, 35, 96)]
        ok = ("ok", 375, 811, 50, 35, 98)
        self.assertEqual(choose(labels + stacked + [ok], 800, 1600), (.5, 828.5/1600))
        for invalid in (labels[1:] + no + [yes], labels[:-1] + no + [yes], labels + [yes],
                        labels + no, labels + no + [yes, yes], labels + no + [(*yes[:-1], 58)],
                        labels + no + [ok], labels + no + [("allow", 175, 841, 75, 35, 96)]):
            self.assertIsNone(choose(invalid, 800, 1600))
        for word in ("microphone", "notifications", "payment", "terms", "account", "install",
                     "network", "contacts", "verification", "location", "tracking", "library"):
            self.assertIsNone(choose(labels + no + [yes, (word, *yes[1:])], 800, 1600))

    def test_synthetic_camera_dialog_crops_cannot_hide_another_permission(self):
        prompt = check["pattern_prompt"]
        frame = (800, 1600, 0, bytes(800 * 1600 * 4))
        title = "camera probe would like to access the camera view a synthetic camera test pattern"
        full = [(s, 130, 566, 90, 33, 97) for s in title.split()]
        full += [("don’t", 185, 840, 76, 37, 93), ("allow", 271, 840, 81, 35, 96),
                 ("allow", 501, 841, 76, 36, 99)]
        def read(action, width, height, gray, mode):
            self.assertEqual(len(gray), width * height)
            return (), [(s, x - (800-width)//2, y - (1600-height)//2, w, h, c) for s, x, y, w, h, c in full]
        original = mock.Mock(return_value=((), full[-3:]))
        crop = mock.Mock(side_effect=read)
        with mock.patch.dict(prompt.__globals__, read_panel=original, recognize=crop), \
                contextlib.redirect_stdout(io.StringIO()):
            for mode in ("11", "6"):
                self.assertEqual(prompt(frame, mode), (539/800, 859/1600))
            for conflict in ("photos", "microphone", "location", "account", "record audio", "network"):
                original.return_value = ((), [(conflict, *full[0][1:])])
                self.assertIsNone(prompt(frame, "6"))
            self.assertEqual(crop.call_count, 2)

    def test_synthetic_camera_sparse_read_can_recheck_both_buttons_in_red(self):
        prompt = check["pattern_prompt"]
        frame = (800, 1600, 0, b"\x90\xa1\xb0\xff" * (800 * 1600))
        title = "allow cameraprobe to access your camera? view a synthetic camera test pattern"
        full = [(s, 130, 565, 90, 33, 97) for s in title.split()]
        full += [("don’t", 185, 840, 76, 37, 93), ("allow", 271, 840, 81, 35, 96),
                 ("allow", 501, 841, 76, 36, 99)]
        uncertain = full.copy()
        uncertain[-3] = (*full[-3][:-1], 50)
        def recognize(action, width, height, gray, mode):
            self.assertEqual(len(gray), width * height)
            self.assertEqual(gray[0], 0x90)
            return (), uncertain if mode == "11" else second
        with mock.patch.dict(prompt.__globals__, read_panel=lambda *args: ((), uncertain),
                             recognize=recognize), contextlib.redirect_stdout(io.StringIO()):
            second = full
            self.assertEqual(prompt(frame, "11"), (539/800, 859/1600))
            for second in (uncertain, full[:-1], full[2:], full + [("microphone", *full[-1][1:])]):
                self.assertIsNone(prompt(frame, "11"))

    def test_camera_crop_must_resolve_the_whole_prompt_in_each_channel(self):
        prompt = check["pattern_prompt"]
        frame = (800, 1600, 0, b"\x90\xa1\xb0\xff" * (800 * 1600))
        title = "allow cameraprobe to access your camera? view a synthetic camera test pattern"
        full = [(s, 130, 565, 90, 33, 97) for s in title.split()]
        full += [("don’t", 185, 840, 76, 37, 93), ("allow", 271, 840, 81, 35, 96),
                 ("allow", 501, 841, 76, 36, 99)]
        for mode, channel in (("11", 0x90), ("6", 0xa1)):
            def recognize(action, width, height, gray, segmentation):
                self.assertEqual(len(gray), width * height)
                self.assertEqual(gray[0], channel)
                flags, parts = next(readings)
                return flags, [(s, x - (800-width)//2, y - (1600-height)//2, w, h, c)
                               for s, x, y, w, h, c in parts]
            incomplete = ((), full[-3:])
            with mock.patch.dict(prompt.__globals__, read_panel=lambda *args: incomplete,
                                 recognize=recognize), contextlib.redirect_stdout(io.StringIO()):
                readings = iter((incomplete, ((), full)))
                self.assertEqual(prompt(frame, mode), (539/800, 859/1600))
                readings = iter((incomplete, ((), full[:-3])))
                self.assertIsNone(prompt(frame, mode))
                for conflict in (((), [("photos", *full[0][1:])]), (("terms-text",), full),
                                 (("ocr-error",), [])):
                    readings = iter((conflict, ((), full)))
                    self.assertIsNone(prompt(frame, mode))
                    self.assertEqual(next(readings), ((), full))

    def test_camera_probe_cannot_run_without_an_opt_in_and_the_live_software_socket(self):
        verify = check["capture_probe"]
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            camera = check["iphone_camera"].Camera(home / "camera.sock")
            criteria = dict(GITHUB_EVENT_NAME="workflow_dispatch", IDROID_TARGET="local",
                            IDROID_CAMERA_PROBE="1", IDROID_SESSION_GPU="1",
                            RUNNER_OS="Linux", RUNNER_ARCH="ARM64")
            def blocked():
                with self.assertRaisesRegex(RuntimeError, "requires the software camera"):
                    verify(None, home / "ikernel", None, camera)
            with mock.patch.dict(os.environ, criteria, clear=True):
                blocked()
            with camera:
                for missing in criteria:
                    with mock.patch.dict(os.environ, {**criteria, missing: ""}, clear=True):
                        blocked()
                docs = home / "root/private/var/mobile/Containers/Data/Application/app/Documents"
                docs.mkdir(parents=True)
                (docs / "CameraProbe-ready").touch()
                with mock.patch.dict(os.environ, criteria, clear=True):
                    with self.assertRaisesRegex(RuntimeError, "clean guest"):
                        verify(None, home / "ikernel", None, camera)

    def test_only_defer_styles_on_a_fresh_unchanged_camera_sheet(self):
        defer = check["defer_camera_styles"]
        frame = (540, 1158, 0, b"\xff" * 540 * 1158 * 4)
        frames = mock.Mock(last=frame, closed=False)
        title = "choose a look photographic styles photo"
        boxes = [(s, 50, 236, 41, 23, 92) for s in title.split()]
        items = [(s, 187 + i * 56, 981, 52, 25, 96) for i, s in enumerate(("set", "up", "later"))]
        flags = check["screen_flags"](b"C", title + " set up later")
        recognize = mock.Mock(return_value=(flags, boxes + items))
        with mock.patch("time.sleep"), mock.patch.object(check["panel"], "touch") as touch, \
                mock.patch.dict(defer.__globals__, {"read_panel": recognize, "foreground": lambda *_: True}), \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertTrue(defer(None, frames))
            self.assertEqual([call.args[1] for call in touch.call_args_list], [0, 2])
            touch.reset_mock()
            for label in ("permission", "tracking", "allow", "microphone", "location", "account", "settings"):
                recognize.return_value = flags, boxes + items + [(label, 20, 523, 89, 22, 96)]
                self.assertFalse(defer(None, frames))
            for invalid in (items[:-1], items * 2, [(*items[0][:5], 82), *items[1:]],
                            items + [(s, x, 400, w, h, v) for s, x, _, w, h, v in items],
                            [(s, x, 400, w, h, v) for s, x, _, w, h, v in items]):
                recognize.return_value = flags, boxes + invalid
                self.assertFalse(defer(None, frames))
            observed = check["screen_flags"](b"C", "look photographic styles photo set up later")
            recognize.return_value = observed, boxes[2:] + items
            self.assertTrue(defer(None, frames))
            self.assertEqual([call.args[1] for call in touch.call_args_list], [0, 2])
            touch.reset_mock()
            recognize.side_effect = [(flags, boxes + items), (flags, boxes[3:] + items)]
            self.assertFalse(defer(None, frames))
            recognize.side_effect = [(flags, boxes + items), (flags + ("access",), boxes + items)]
            self.assertFalse(defer(None, frames))
            def changing(*args):
                frames.last = (*frame[:2], 1, frame[3])
                return flags, boxes + items
            recognize.side_effect = changing
            self.assertFalse(defer(None, frames))
            touch.assert_not_called()

    def test_camera_can_stream_behind_style_picker(self):
        run = check["camera_session"]
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            (home / "root/private/var/idroid").mkdir(parents=True)
            camera = check["iphone_camera"].Camera(home / "camera.sock")
            frames = mock.Mock(closed=False, count=0)
            def wait(proc, seconds, predicate):
                frames.count += 1
                if seconds == 30:
                    return predicate()
                if seconds == 15:
                    camera.sent.update((0, 1))
                    self.assertFalse(predicate())
                    return False
                self.assertEqual(seconds, 35)
                self.assertFalse(camera.hold_chart.is_set())
                self.assertFalse(camera.sent)
                camera.sent.add(1)
                self.assertFalse(predicate())
                camera.sent.add(0)
                return predicate()
            def picker(kernel, frame_source):
                self.assertTrue(camera.hold_chart.is_set())
                self.assertEqual(len(camera.sent), 2)
                return True
            with mock.patch("time.sleep"), contextlib.redirect_stdout(io.StringIO()), \
                    mock.patch.object(check["iphone_camera"], "viewfinder_phase", side_effect=[0, 1, 0]), \
                    mock.patch.dict(run.__globals__, {"wait_for": wait, "foreground": lambda *_: True,
                                                       "defer_camera_styles": picker}):
                self.assertTrue(run(None, home / "ikernel", frames, camera))
                self.assertFalse(camera.hold_chart.is_set())

    def test_camera_chart_and_viewfinder_detector(self):
        camera = check["iphone_camera"]
        w, h = camera.WIDTH, camera.HEIGHT
        for phase in (0, 1):
            data = camera.chart(phase)
            self.assertEqual(len(data), w * h * 3 // 2)
            self.assertEqual(data[:w*h], bytes((120,)) * (w*h))
            # Convert NV12 to four complete RGBA tiles independently of
            # the foreground matcher. A single colour or blank is no pass.
            def tile(x, y):
                offset = w*h + y*w//2 + x
                u, v = (c - 128 for c in data[offset:offset+2])
                return bytes((round(120 + 1.402*v), round(120 - .344*u - .714*v),
                              round(120 + 1.772*u), 255))
            frame = b"".join((tile(0, y) * (w//2) + tile(w//2, y) * (w//2)) * (h//2)
                             for y in (0, h//2))
            self.assertEqual(camera.viewfinder_phase((w, h, 0, frame)), phase)
            for invalid in (None, (w, h, 0, frame[:50]), (w, h, 0, tile(0, 0) * (w*h)),
                            (w, h, 0, b"\x00" * (w*h*4))):
                self.assertIsNone(camera.viewfinder_phase(invalid))

    @unittest.skipUnless(hasattr(socket, "SO_PEERCRED"), "requires the Linux socket peer check")
    def test_full_hd_camera_delivers_the_matching_nv12_pattern(self):
        camera = check["iphone_camera"]
        receive = check["panel"].recv_exact
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "camera.sock"
            with camera.Camera(path, full_hd=True) as server:
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                    peer.settimeout(4)
                    peer.connect(str(path))
                    peer.sendall(b"\x05")
                    self.assertEqual(struct.unpack("<4I", receive(peer, 16)), (1920, 1080, 1920, 1080))
                    tag, ts = struct.unpack("<BQ", receive(peer, 9))
                    self.assertEqual(tag, 0)
                    self.assertGreater(ts, 0)
                    data = receive(peer, 1920 * 1080 * 3 // 2)
                    self.assertEqual(data, camera.chart(0, True))
                    self.assertEqual(data[-2:], bytes((84, 64)))
            self.assertGreaterEqual(server.frames["back"], 1)

    @unittest.skipUnless(hasattr(socket, "SO_PEERCRED"), "requires the Linux socket peer check")
    def test_only_complete_shutter_commands_return_a_synthetic_still(self):
        camera = check["iphone_camera"]
        receive = check["panel"].recv_exact
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "camera.sock"
            for permitted in (False, True):
                with camera.Camera(path, still=permitted) as server:
                    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                        peer.settimeout(4)
                        peer.connect(str(path))
                        peer.sendall(b"\x05")
                        self.assertEqual(struct.unpack("<4I", receive(peer, 16)), (640, 480, 640, 480))
                        def frame():
                            tag, ts = struct.unpack("<BQ", receive(peer, 9))
                            self.assertIn(receive(peer, 640 * 480 * 3 // 2), (camera.chart(0), camera.chart(1)))
                            return tag
                        # Split both payloads, including shutter-like parameter values.
                        peer.sendall(b"\x05\x06\x01")
                        self.assertEqual([frame(), frame()], [0, 0])
                        peer.sendall(b"\x03\x80\x01\x03")
                        self.assertEqual([frame(), frame()], [0, 0])
                        peer.sendall(b"\x01\x04\x02\x01")
                        self.assertEqual(sum(frame() for _ in range(4)), int(permitted))
                    self.assertEqual(server.stills["back"], int(permitted))

    @unittest.skipUnless(hasattr(socket, "SO_PEERCRED"), "requires the Linux socket peer check")
    def test_synthetic_camera_stream_has_monotonic_frames_and_rejects_other_modes(self):
        camera = check["iphone_camera"]
        receive = check["panel"].recv_exact
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "camera.sock"
            with camera.Camera(path) as server:
                for mode in (8, 10, 5, 6, 7):
                    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                        peer.settimeout(4)
                        peer.connect(str(path))
                        peer.sendall(bytes((mode,)))
                        if mode == 8:
                            self.assertEqual(peer.recv(1), b"")
                            continue
                        if mode == 10:
                            self.assertEqual(receive(peer, 4), struct.pack("<f", 1.0))
                            continue
                        self.assertEqual(struct.unpack("<4I", receive(peer, 16)), (640, 480, 640, 480))
                        previous = 0
                        for n in range(11 if mode == 5 else 1):
                            tag, ts = struct.unpack("<BQ", receive(peer, 9))
                            self.assertEqual(tag, 0)
                            self.assertGreater(ts, previous)
                            previous = ts
                            self.assertEqual(receive(peer, 640 * 480 * 3 // 2), camera.chart(n // 10))
            self.assertFalse(path.exists())
            self.assertEqual(server.connections, {"back": 1, "ultra-wide": 1, "front": 1, "other": 1, "zoom": 1})
            self.assertEqual(set(server.frames), {"back", "ultra-wide", "front"})
            self.assertEqual(server.sent, {0, 1})
            self.assertFalse(any(t.is_alive() for t in server.workers))

    def test_no_network_pass_from_a_page_alone(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            for flags in ("++-+-++", "++-++C+", "+++-+++", "???????"):
                self.assertFalse(check["network_evidence"]("++-+R+++" + flags))
            self.assertTrue(check["network_evidence"]("++-+R+++++-++++"))
            self.assertFalse(check["network_evidence"]("++-+R++H++-++++"))
        self.assertNotIn("private", out.getvalue())

    def test_not_run_on_device(self):
        with mock.patch.dict(os.environ, {"IDROID_TARGET": "app"}, clear=True):
            with self.assertRaises(SystemExit):
                check["main"]()


if __name__ == "__main__":
    unittest.main()
