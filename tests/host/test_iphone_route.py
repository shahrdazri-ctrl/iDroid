# SPDX-License-Identifier: GPL-3.0-or-later
import contextlib
import io
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

with mock.patch.object(sys, "path", list(sys.path)):
    session = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/iphone-session.py"))
route = session["iphone_route"]


class RouteTest(unittest.TestCase):
    def setUp(self):
        self.selected = dict(dev="eth0", gateway="192.0.2.1", prefsrc="192.0.2.24")
        self.default = dict(dev="eth0", gateway="192.0.2.1", dst="default")
        self.link = dict(ifindex=16, ifname="eth0", link_type="ether", flags=["LOWER_UP", "UP"],
                         addr_info=[dict(local="192.0.2.24", prefixlen=24, scope="global", family="inet")])

    def record(self):
        return route.ethernet_record([self.selected], [self.default], [self.link])

    def test_exact_android_route_record_and_direct_link(self):
        self.assertEqual(self.record(), bytes.fromhex("c0000218 ffffff00 c0000201 00001015"))
        del self.selected["gateway"]
        self.assertIsNone(self.record())
        del self.default["gateway"]
        self.assertEqual(self.record(), bytes.fromhex("c0000218 ffffff00 00000000 00001015"))

    def test_missing_stale_and_ambiguous_routes_do_not_publish(self):
        for target, key, values in (
                (self.selected, "prefsrc", ("192.0.2.19", "bogus", "127.0.0.1")),
                (self.link, "link_type", ("loopback", "none")),
                (self.link, "ifindex", (1, -1, 0x1000000, None)),
                (self.link, "flags", ([], ["UP"])),
                (self.link["addr_info"][0], "prefixlen", (-1, 33, None)),
                (self.default, "dev", ("other",)),
                (self.default, "dst", ("192.0.2.0/24",))):
            for value in values:
                with mock.patch.dict(target, {key: value}):
                    self.assertIsNone(self.record())
        self.assertIsNone(route.ethernet_record([], [], []))
        self.assertIsNone(route.ethernet_record([self.selected], [self.default], [self.link] * 2))

    def test_same_ipv4_dns_as_the_linux_host_including_local_stub(self):
        self.assertEqual(route.ipv4_resolvers(
            b"# nameserver 192.0.2.2\nsearch example.invalid\n nameserver\t127.0.0.53 # stub\n"
            b"nameserver 127.0.0.53\nnameserver 192.0.2.5\nnameserver 192.0.2.6\n"
            b"nameserver 192.0.2.7\nnameserver 192.0.2.8\n"),
            b"127.0.0.53\n192.0.2.5\n192.0.2.6\n192.0.2.7\n")
        for bad in (b"\x80", b"0.0.0.0", b"224.0.0.1", b"255.255.255.255", b"::1", b"bad"):
            self.assertEqual(route.ipv4_resolvers(b"nameserver " + bad + b"\n"), b"")

    def test_no_dns_is_detected_before_the_publisher_claims_the_lock(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, IDROID_PUBLISH_ROUTE="1"), \
                mock.patch.object(route, "current_route", return_value=self.record()), \
                mock.patch.object(route, "current_dns", return_value=b""):
            home = Path(tmp)
            with self.assertRaisesRegex(RuntimeError, "IPv4 nameserver"), route.publish(home):
                self.fail("accepted route with no resolvers")
            self.assertEqual([], list(home.iterdir()))

    def test_publisher_only_holds_the_posix_lock_during_boot(self):
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, IDROID_PUBLISH_ROUTE="1"), \
                mock.patch.object(route, "current_route", return_value=self.record()), \
                mock.patch.object(route, "current_dns", return_value=b"192.0.2.8\n"), \
                contextlib.redirect_stdout(output):
            home = Path(tmp)
            with self.assertRaisesRegex(RuntimeError, "boot failure"), route.publish(home):
                self.assertEqual((home / "network-v4").read_bytes(), self.record())
                self.assertEqual((home / "network-dns").read_bytes(), b"192.0.2.8\n")
                # Android and the kernel use process locks, not flock().
                child = subprocess.run([sys.executable, "-c",
                    "import fcntl,sys\n"
                    "with open('network-dns.lock','r') as f:\n"
                    " try: fcntl.lockf(f, fcntl.LOCK_SH|fcntl.LOCK_NB)\n"
                    " except BlockingIOError: sys.exit(0)\n"
                    " sys.exit(1)"], cwd=tmp, timeout=10)
                self.assertEqual(0, child.returncode)
                raise RuntimeError("boot failure")
            self.assertEqual([], list(home.iterdir()))
        self.assertNotIn("192.", output.getvalue())

    def test_never_overwrite_or_delete_other_publishers(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, IDROID_PUBLISH_ROUTE="1"), \
                mock.patch.object(route, "current_route", return_value=self.record()) as sample, \
                mock.patch.object(route, "current_dns", return_value=b"192.0.2.8\n"):
            home = Path(tmp)
            with mock.patch.dict(os.environ, IDROID_PUBLISH_ROUTE="0"), route.publish(home):
                self.assertEqual([], list(home.iterdir()))
                sample.assert_not_called()
            for name in ("network-dns", "network-dns.lock", "network-v4", "network-path", "network-v6"):
                file = home / name
                file.write_bytes(b"old")
                with self.assertRaises((FileExistsError, RuntimeError)), route.publish(home):
                    self.fail("accepted another publisher")
                self.assertEqual([file], list(home.iterdir()))
                self.assertEqual(file.read_bytes(), b"old")
                file.unlink()
            file = home / "network-v4"
            with route.publish(home):
                replacement = home / "new"
                replacement.write_bytes(b"replacement")
                replacement.replace(file)
            self.assertEqual(file.read_bytes(), b"replacement")

    def test_path_summary_only_emits_fixed_markers(self):
        summarize = session["route_summary"]
        self.assertEqual(summarize("++--"), "satisfied Ethernet")
        self.assertEqual(summarize("++--+++--"), "satisfied Ethernet DNS IPv4 IPv6")
        for data in ("++", "fixture", "++-?", "+++-++++++", "????"):
            self.assertEqual("unknown", summarize(data))
