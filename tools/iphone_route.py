# SPDX-License-Identifier: GPL-3.0-or-later
"""Publish the disposable Linux runner's own Ethernet route for a guest test."""
import contextlib
import fcntl
from ipaddress import IPv4Address, IPv4Network
import json
import os
import struct
import subprocess


def ethernet_record(routes, defaults, links):
    # Use the same documentation-only destination as net_ipv4_source().
    # An interface carrying one specific route is not necessarily the
    # default. Never guess the gateway, interface, cost or active source.
    if len(routes) != 1:
        return None
    route = routes[0]
    name = route.get("dev")
    if not name or not any(d.get("dst") == "default" and d.get("dev") == name and
                           d.get("gateway") == route.get("gateway") for d in defaults):
        return None
    candidates = [link for link in links if link.get("ifname") == name]
    if len(candidates) != 1:
        return None
    link = candidates[0]
    index = link.get("ifindex")
    if (link.get("link_type") != "ether" or type(index) is not int or not 1 < index <= 0xffffff or
            not {"UP", "LOWER_UP"}.issubset(link.get("flags", ()))):
        return None
    addr = [a for a in link.get("addr_info", ()) if a.get("family") == "inet" and
            a.get("scope") == "global" and a.get("local") == route.get("prefsrc")]
    if len(addr) != 1:
        return None
    prefix = addr[0].get("prefixlen")
    if type(prefix) is not int or not 0 <= prefix <= 32:
        return None
    try:
        source = IPv4Address(addr[0].get("local"))
        router = IPv4Address(route.get("gateway", "0.0.0.0"))
    except ValueError:
        return None
    if (source.is_unspecified or any(ip.is_loopback or ip.is_multicast for ip in (source, router))
            or source == router):
        return None
    flags = (index << 8) | 1 | 4 | 16  # default, known transport, Ethernet
    return source.packed + IPv4Network((0, prefix)).netmask.packed + router.packed + struct.pack("!I", flags)


def current_route():
    def ip(*args):
        result = subprocess.run(["ip", "-j", *args], capture_output=True, check=True, timeout=5)
        return json.loads(result.stdout)

    return ethernet_record(ip("-4", "route", "get", "192.0.2.1"),
                           ip("-4", "route", "show", "default"), ip("addr", "show"))


@contextlib.contextmanager
def publish(home):
    """Hold a publisher lock across one boot. No host DNS overrides."""
    if os.environ.get("IDROID_PUBLISH_ROUTE") != "1":
        yield
        return
    record = current_route()
    if not record:
        raise RuntimeError("No unique IPv4 Ethernet route on this runner")
    if any(os.path.lexists(home / file) for file in ("network-v6", "network-dns", "network-path")):
        raise RuntimeError("Expected a clean runner without network overrides")
    # No previous publisher may be present. Create and remove only our
    # own two files. The kernel additionally checks the live socket source.
    with contextlib.ExitStack() as cleanup:
        def create(name):
            path = home / name
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            cleanup.callback(os.close, fd)

            def unlink_ours():
                with contextlib.suppress(FileNotFoundError):
                    if os.path.samestat(os.fstat(fd), path.lstat()):
                        path.unlink()

            cleanup.callback(unlink_ours)
            return fd

        lock = create("network-dns.lock")
        route = create("network-v4")
        if len(record) != 16 or os.write(route, record) != len(record):
            raise RuntimeError("Incomplete IPv4 route publication")
        fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        print("Guest network  published the runner's IPv4 Ethernet route without DNS overrides")
        yield
