# SPDX-License-Identifier: GPL-3.0-or-later
"""Classify service failures on the disposable iPhone without logging guest data."""
from collections import Counter
import plistlib
import re

# Match both the job label and its Mach services. A client can ask only
# for an endpoint name (for instance, an unrelated name served by imagent).
# Never send free-form service names from a log or a plist to the runner.
JOBS = frozenset("""
    amsaccountsd appstored itunesstored jetpackassetd storekitd amsengagementd itunescloudd
    nsurlsessiond apsd accountsd appleaccountd akd appleidsetupd AuthenticationServicesAgent
    devicecheckd trustd networkd locationd cloudd fairplayd imagent identityservicesd
    cdpd adid ctkd followupd familycircled askpermissiond ScreenTimeSettingsAgent FamilyControlsAgent
    ManagedSettingsAgent icloudmailagent gamed bird syncdefaultsd fileproviderd
    transparencyd communicationtrustd UsageTrackingAgent appmanagedfeaturesd
    videosubscriptionsd frauddefensed adprivacyd contextstored biomesyncd cloudpaird
    CommCenter passd walletd mobileactivationd tccd installd lsd searchpartyd findmydeviced
    cameracaptured mediaserverd mediaremoted coreaudiod mediaanalysisd photoanalysisd
    photosd assetsd videocodecd replayd photolibraryd audioaccessoryd
    CommCenterMobileHelper privacyaccountingd analyticsd symptomsd networkserviceproxy
    softwareupdated triald parsecd corespotlightservice donation-agent coreduetd suggestd
    routined atc backupd sociallayerd StatusKitAgent nfcd
    intelligenceplatformd intelligencecontextd spotlightknowledged watchlistd useractivityd
    remotepairingdeviced remoteappintentsd siriknowledged
    mobileassetd duetexpertd siriappintentsd callservicesd
""".split())
CLIENTS = {
    "store": {b"AppStore", b"StoreKitUIService", b"AppStoreUIService", b"amsaccountsd", b"appstored",
              b"itunesstored", b"jetpackassetd", b"amsengagementd", b"storekitd"},
    "account": {b"Preferences", b"appleaccountd", b"accountsd", b"appleidsetupd", b"akd",
                b"AuthenticationServicesAgent", b"imagent", b"identityservicesd"},
    "camera": {b"Camera", b"CamRunner", b"cameracaptured"},
}
LOOKUP = re.compile(rb"failed lookup: name = ([A-Za-z0-9._-]+),[^\r\n]*requestor = ([A-Za-z0-9._-]+)\[")
SERVICE = re.compile(rb"\bcom\.apple\.[a-zA-Z0-9_.-]+")
INVALIDATED = re.compile(rb"\bNSCocoaErrorDomain Code=4099\b")

# Match only complete kernel/trap.cpp return records, never stderr or
# free-form messages. The four syscall arguments and the thread number
# are neither captured nor reported. A successful connect may be local,
# and a nonblocking connect has not completed yet.
SOCKET_RETURN = re.compile(
    rb"\[[0-9]{1,10}\] (socket|connectx?|connect_nocancel|bind|[gs]etsockopt|"
    rb"necp_client_action|(?:sendmsg|recvmsg)(?:_x|_nocancel)?|(?:sendto|recvfrom)(?:_nocancel)?)"
    rb"\((?:(?:0|0x[0-9a-f]{1,16}), ){3}(?:0|0x[0-9a-f]{1,16})\) = "
    rb"(?:(?:errno (0x[0-9a-f]{1,2}))|0|0x[0-9a-f]{1,16})\n"
)
# Darwin ABI, matching the network errors in kernel/darwin.cpp.
SOCKET_ERRORS = {
    1: "EPERM", 9: "EBADF", 12: "ENOMEM", 13: "EACCES", 14: "EFAULT", 19: "ENODEV",
    22: "EINVAL", 24: "EMFILE", 32: "EPIPE", 38: "ENOTSOCK", 40: "EMSGSIZE",
    42: "ENOPROTOOPT", 43: "EPROTONOSUPPORT", 45: "ENOTSUP", 47: "EAFNOSUPPORT",
    48: "EADDRINUSE", 49: "EADDRNOTAVAIL", 50: "ENETDOWN", 51: "ENETUNREACH",
    52: "ENETRESET", 53: "ECONNABORTED", 54: "ECONNRESET", 55: "ENOBUFS", 57: "ENOTCONN",
    60: "ETIMEDOUT", 61: "ECONNREFUSED", 64: "EHOSTDOWN", 65: "EHOSTUNREACH", 78: "ENOSYS",
}


def socket_result(line):
    """Group socket failures without retaining identifiers, addresses or payloads."""
    if (not line.startswith(b"[") or (b") = errno " not in line and b"] connect" not in line)
            or not (m := SOCKET_RETURN.fullmatch(line))):
        return None
    call = m[1].removesuffix(b"_nocancel").decode("ascii")
    code = int(m[2], 16) if m[2] else 0
    if call in ("connect", "connectx") and code in (0, 36, 37):
        return call + (" returned" if not code else " pending")
    if code in SOCKET_ERRORS:
        return call + " " + SOCKET_ERRORS[code]
    return None


def category(name):
    return next((token for token in name.split(".") if token in JOBS), "other")


def endpoints(root, name):
    path = root / "System/Library/xpc" / name
    try:
        if (not path.is_file() or path.is_symlink() or not path.resolve().is_relative_to(root.resolve())
                or path.stat().st_size > 32 << 20):
            return None
        with path.open("rb") as f:
            jobs = plistlib.load(f, fmt=plistlib.FMT_BINARY)["LaunchDaemons"]
    except (KeyError, TypeError, ValueError, OverflowError, OSError):
        return None
    if not isinstance(jobs, dict):
        return None
    result = {}
    for job in jobs.values():
        if not isinstance(job, dict) or not isinstance(job.get("Label"), str):
            continue
        services = job.get("MachServices")
        if isinstance(services, dict):
            label = category(job["Label"])
            for service in services:
                if isinstance(service, str):
                    result[service] = label
    return result


def classify(name, original, current):
    if original is None or current is None:
        return category(name)
    if name in current:
        return current[name] + " registered"
    if name in original:
        return original[name] + " omitted"
    return category(name)


def failed_lookups(root, lines, events=None, clients="store"):
    """Count launchd failures separately from invalidated XPC connections."""
    folder = root / "private/var/log"
    if not folder.is_dir() or not folder.resolve().is_relative_to(root.resolve()):
        return "log directory unavailable"
    original = endpoints(root, "launchd.plist.orig")
    current = endpoints(root, "launchd.plist")
    counts = Counter()
    for log in folder.rglob("launchd.log"):
        if not log.is_file() or log.is_symlink() or not log.resolve().is_relative_to(folder.resolve()):
            continue
        counts["files"] += 1
        for line in lines(log):
            hit = LOOKUP.search(line)
            if hit and hit[2] in CLIENTS[clients]:
                counts[classify(hit[1].decode("ascii"), original, current)] += 1
    if events is not None:
        for line in lines(events):
            if b"4099" not in line or not INVALIDATED.search(line):
                continue
            # A service and a client can appear in the same error. Report
            # mentions separately, without attributing causation to either.
            labels = {classify(s.rstrip(b".").decode("ascii"), original, current)
                      for s in SERVICE.findall(line)}
            for label in labels or {"unspecified"}:
                counts["4099 mentions " + label] += 1
    return sorted(counts.items()) or "launchd log unavailable"
