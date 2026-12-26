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
