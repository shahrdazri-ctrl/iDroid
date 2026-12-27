# SPDX-License-Identifier: GPL-3.0-or-later
"""Classify service failures on the disposable iPhone without logging guest data."""
from collections import Counter
from pathlib import Path
import plistlib
import re

# Three one-byte indexes per completed DNS-SD request in SessionDns.c.
# Keep the caller, service group and answer families separate from the
# transport checks made by the test helper.
DNS_CLIENTS = {"I": "AppStore", "S": "appstored", "T": "itunesstored", "M": "amsaccountsd",
               "N": "nsurlsessiond",
               "K": "StoreKit services", "A": "account services", "P": "helper", "D": "fixture",
               "F": "AppFinder", "?": "unknown client"}
DNS_SERVICES = {"p": "apps", "l": "itunes", "t": "TestFlight", "a": "account",
                "c": "apps subdomain", "i": "itunes subdomain", "m": "assets", "u": "iCloud",
                "d": "CDN", "r": "charts", "o": "other Apple", "x": "other"}
DNS_FAMILIES = {"b": "dual", "4": "IPv4", "6": "IPv6", "-": "no answers"}


def dns_lookups(data):
    if len(data) > 12288 or len(data) % 3:
        return "invalid data"
    counts = Counter()
    for i in range(0, len(data), 3):
        client, service, family = map(chr, data[i:i+3])
        if client not in DNS_CLIENTS or service not in DNS_SERVICES or family not in DNS_FAMILIES:
            return "invalid data"
        counts[f"{DNS_CLIENTS[client]} {DNS_SERVICES[service]} {DNS_FAMILIES[family]}"] += 1
    return sorted(counts.items()) or "no observed lookups"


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
    SpringBoard backboardd runningboardd launchd UserEventAgent-System
    cfprefsd distnoted notifyd aggregated analyticsagent
    lockdownd lockdown dasd dmd ScreenTimeAgent deviceconfigurationd DeviceConfigurationAgent
    containermanagerd MobileFileIntegrity mobile_installation_proxy misagent fairplayd.H2
    AppStore AppStoreUIService StoreKitUIService StoreKitService AppleIDAuthAgent AuthKitUIService
    bookassetd itunesartworkd storeuid storebookkeeperd marketplacekitd managedappdistributiond
    appconduitd adservicesd AdPlatforms configd mDNSResponder nsurlstoraged
    nehelper nesessionmanager wifid rapportd securityd trustdFileHelper securityuploadd
    logd triald_system assistantd searchd findmylocated chronod
    companionappd sharingd donotdisturbd biomed filecoordinationd
    webinspectord WebContent Networking managedconfigurationd
    dataaccessd CoreServicesUIAgent corespotlightd spotlightd
    mobiletimerd usernotificationsd bulletindistributord linkd
    financed medialibraryd gamepolicyd geod timed timezoneupdates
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
# Service mentions alongside the XPC errors and media errors encountered
# by the signed-out guest. Do not label a service as their cause.
SERVICE_ERRORS = re.compile(
    rb"\b(?:NSCocoaErrorDomain Code=(4097|4099)|AMSErrorDomain Code=(1|11|12|314)|"
    rb"NSPOSIXErrorDomain Code=(19))(?=[ \t\r\n,}]|$)"
)

# Match only complete kernel/trap.cpp return records, never stderr or
# free-form messages. The only argument information reported is a fixed
# name for a recognized operation. A successful connect may be local,
# and a nonblocking connect has not completed yet.
SOCKET_RETURN = re.compile(
    rb"\[[0-9]{1,10}\] (socket|connectx?|connect_nocancel|bind|[gs]etsockopt|"
    rb"necp_client_action|(?:sendmsg|recvmsg)(?:_x|_nocancel)?|(?:sendto|recvfrom)(?:_nocancel)?)"
    rb"\((?:0|0x[0-9a-f]{1,16}), (0|0x[0-9a-f]{1,16}), (0|0x[0-9a-f]{1,16}), "
    rb"(?:0|0x[0-9a-f]{1,16})\) = (?:(?:errno (0x[0-9a-f]{1,2}))|0|0x[0-9a-f]{1,16})\n"
)
# Interface numbers from XNU bsd/net/necp.h, bsd/sys/socket{,_private}.h
# and bsd/netinet/{tcp_private,udp}.h. Unknown operations stay anonymous.
NECP_ACTIONS = {
    5: "COPY_LIST", 6: "REQUEST_NEXUS_INSTANCE", 7: "AGENT", 10: "SET_STATISTICS",
    11: "COPY_ROUTE_STATISTICS", 12: "AGENT_USE", 13: "MAP_SYSCTLS", 14: "UPDATE_CACHE",
    15: "COPY_CLIENT_UPDATE", 21: "GET_INTERFACE_ADDRESS", 27: "GET_FLOW_STATISTICS",
}
SOCKET_OPTIONS = {
    0xffff: ("SO", {
        0x1025: "REUSESHAREUID", 0x1026: "NOTIFYCONFLICT", 0x1100: "DEFUNCTOK", 0x1103: "FLUSH",
        0x1115: "MARK_CELLFALLBACK", 0x1117: "QOSMARKING_POLICY_OVERRIDE", 0x1122: "MPKL_SEND_INFO",
        0x1123: "STATISTICS_EVENT", 0x1124: "WANT_KEV_SOCKET_CLOSED", 0x1125: "MARK_KNOWN_TRACKER",
        0x1126: "MARK_KNOWN_TRACKER_NON_APP_INITIATED", 0x1127: "MARK_WAKE_PKT", 0x1128: "RECV_WAKE_PKT",
        0x1129: "MARK_APPROVED_APP_DOMAIN", 0x1130: "FALLBACK_MODE", 0x1132: "MARK_CELLFALLBACK_UUID",
        0x1133: "APPLICATION_ID", 0x1134: "BINDTODEVICE", 0x1135: "MARK_DOMAIN_INFO_SILENT",
        0x1136: "MAX_PACING_RATE", 0x1137: "CONNECTION_IDLE",
    }),
    6: ("TCP", {0x205: "ADAPTIVE_READ_TIMEOUT", 0x207: "ADAPTIVE_WRITE_TIMEOUT",
                0x208: "NOTIMEWAIT", 0x209: "DISABLE_BLACKHOLE_DETECTION", 0x210: "ECN_MODE",
                0x211: "KEEPALIVE_OFFLOAD", 0x212: "NOTIFY_ACKNOWLEDGEMENT", 0x215: "RXT_MINIMUM_TIMEOUT",
                0x218: "FASTOPEN_FORCE_ENABLE", 0x21b: "ENABLE_L4S"}),
    17: ("UDP", {2: "KEEPALIVE_OFFLOAD"}), 0: ("IP", {}), 41: ("IPV6", {}),
}
# Darwin ABI, matching the network errors in kernel/darwin.cpp.
SOCKET_ERRORS = {
    1: "EPERM", 9: "EBADF", 12: "ENOMEM", 13: "EACCES", 14: "EFAULT", 19: "ENODEV",
    22: "EINVAL", 24: "EMFILE", 32: "EPIPE", 38: "ENOTSOCK", 40: "EMSGSIZE",
    42: "ENOPROTOOPT", 43: "EPROTONOSUPPORT", 45: "ENOTSUP", 47: "EAFNOSUPPORT",
    48: "EADDRINUSE", 49: "EADDRNOTAVAIL", 50: "ENETDOWN", 51: "ENETUNREACH",
    52: "ENETRESET", 53: "ECONNABORTED", 54: "ECONNRESET", 55: "ENOBUFS", 57: "ENOTCONN",
    60: "ETIMEDOUT", 61: "ECONNREFUSED", 64: "EHOSTDOWN", 65: "EHOSTUNREACH", 78: "ENOSYS",
}


# This order is also passed to ikernel's --only. Its filtered TCP
# summaries identify a program by position, never by a name from a log.
STORE_TRACE_CLIENTS = ("AppStore", "appstored", "amsaccountsd", "itunesstored")
SERVICE_CLIENTS = STORE_TRACE_CLIENTS + ("nsurlsessiond", "storekitd", "akd", "appleaccountd", "jetpackassetd")
NETWORK_SAMPLE = re.compile(
    rb"\[net ([1-9])\] (?:socket error ([0-9]{1,3})|tcp (query|close) tx([0-2]) rx([0-2])"
    rb"(?: group ([a-z?*]))?)\n")
PEER_GROUPS = {**DNS_SERVICES, "?": "unmatched", "*": "shared"}
TRANSFER = ("0-1", "2-8191", "8192+")


def transport_sample(line):
    hit = NETWORK_SAMPLE.fullmatch(line)
    if not hit or int(hit[1]) > len(SERVICE_CLIENTS):
        return None
    program = SERVICE_CLIENTS[int(hit[1]) - 1]
    if hit[2]:
        code = int(hit[2])
        return program + " SO_ERROR " + ("clear" if not code else SOCKET_ERRORS.get(code, "other"))
    sample = f"{program} TCP {hit[3].decode('ascii')} tx {TRANSFER[int(hit[4])]} rx {TRANSFER[int(hit[5])]}"
    if not hit[6]:
        return sample
    group = PEER_GROUPS.get(hit[6].decode("ascii"))
    return f"{sample} DNS match {group}" if group else None


# Names in these expressions are the complete vocabulary emitted by
# kernel/profile_log.h. Never surface a free-form query or its answer.
SYSTEM_QUERY = re.compile(
    rb"\[profile ([1-9])\] sysctl (model|release|memory|feature|cluster[01]?|cores|clock|cpu|cache|other) ([0-9]{1,3})\n")
REGISTRY_GROUP = (rb"(model|platform|network|storage|power|display|graphics|agx|resources|resource-child|"
                  rb"input|diagnostics|security|service|root|relative|chosen|cpu|options|peripheral|tree|other)")
REGISTRY_QUERY = re.compile(rb"\[profile ([1-9])\] (match|property|target|path|copy-from|copy-to) " + REGISTRY_GROUP +
                            rb" ([01])\n")
PROPERTY_QUERY = re.compile(rb"\[profile ([1-9])\] (property|bytes) " + REGISTRY_GROUP +
                            rb" ([01]) on " + REGISTRY_GROUP + rb"\n")


def profile_sample(line):
    if not line.startswith(b"[profile "):
        return None
    if hit := SYSTEM_QUERY.fullmatch(line):
        result = {0: "ok", 2: "absent", 12: "short", 14: "fault"}.get(int(hit[3]), "error")
        return f"{SERVICE_CLIENTS[int(hit[1])-1]} sysctl {hit[2].decode('ascii')} {result}"
    if hit := REGISTRY_QUERY.fullmatch(line) or PROPERTY_QUERY.fullmatch(line):
        result = "present" if hit[4] == b"1" else "absent"
        if hit.re is PROPERTY_QUERY:
            result += " on " + hit[5].decode("ascii")
        return f"{SERVICE_CLIENTS[int(hit[1])-1]} registry {hit[2].decode('ascii')} {hit[3].decode('ascii')} {result}"
    return None


def socket_result(line):
    """Group socket failures without retaining identifiers, addresses or payloads."""
    if line.startswith(b"[net "):
        return transport_sample(line)
    if (not line.startswith(b"[") or (b") = errno " not in line and b"] connect" not in line)
            or not (m := SOCKET_RETURN.fullmatch(line))):
        return None
    call = m[1].removesuffix(b"_nocancel").decode("ascii")
    code = int(m[4], 16) if m[4] else 0
    if call in ("connect", "connectx") and code in (0, 36, 37):
        return call + (" returned" if not code else " pending")
    if code in SOCKET_ERRORS:
        result = call + " " + SOCKET_ERRORS[code]
        if call == "necp_client_action" and code == 45:
            return result + " " + NECP_ACTIONS.get(int(m[2], 16), "other")
        if call in ("setsockopt", "getsockopt") and code == 42:
            level, names = SOCKET_OPTIONS.get(int(m[2], 16), ("other", {}))
            return result + " " + level + "_" + names.get(int(m[3], 16), "other")
        return result
    return None


# The allowlist is the checked-in Darwin syscall table used by kernel/trap.cpp.
# No process IDs, arguments, file names or guest-supplied names are reported.
def bsd_names():
    try:
        source = Path(__file__).resolve().parents[1] / "kernel/gen/trap_names.inc"
        table = source.read_bytes().partition(b" kBsd[")[2].partition(b"};")[0]
    except OSError:
        return frozenset()
    return frozenset(re.findall(rb'\{"([a-z0-9_]{1,64})", [0-9]+\}', table))


BSD_CALLS = bsd_names()
BSD_FAILURE = re.compile(
    rb"\[[0-9]{1,10}\] ([a-z0-9_]{1,64})\((0|0x[0-9a-f]{1,16}), (?:0|0x[0-9a-f]{1,16}), "
    rb"(0|0x[0-9a-f]{1,16}), (?:0|0x[0-9a-f]{1,16})\) = errno (0x[0-9a-f]{1,2})\n"
)
ABI_ERRORS = {19: "ENODEV", 22: "EINVAL", 45: "ENOTSUP", 78: "ENOSYS", 102: "EOPNOTSUPP"}
# Interface selectors from XNU bsd/sys/proc_info{,_private}.h. Only
# identify a query when its selector is defined for this operation.
PROC_QUERIES = {
    1: "LISTPIDS", 2: "PIDINFO", 3: "PIDFDINFO", 5: "SETCONTROL",
    6: "PIDFILEPORTINFO", 8: "DIRTYCONTROL", 9: "PIDRUSAGE",
    10: "PIDORIGINATORINFO", 11: "LISTCOALITIONS", 12: "CANUSEFGHW",
    13: "PIDDYNKQUEUEINFO", 14: "UDATA_INFO", 15: "SET_DYLD_IMAGES",
}
PROC_FLAVORS = {
    2: {5: "THREADINFO", 6: "LISTTHREADS", 7: "REGIONINFO", 10: "THREADPATHINFO",
        12: "WORKQUEUEINFO", 14: "LISTFILEPORTS", 15: "THREADID64INFO", 19: "ARCHINFO",
        21: "NOTEEXIT", 26: "LISTUPTRS", 27: "LISTDYNKQUEUES", 28: "LISTTHREADIDS",
        29: "VMRTFAULTINFO", 32: "IPCTABLEINFO", 33: "THREADSCHEDINFO", 34: "THREADCOUNTS"},
    3: {3: "SOCKETINFO", 4: "PSEMINFO", 5: "PSHMINFO", 7: "KQUEUEINFO",
        9: "KQUEUE_EXTINFO", 10: "CHANNELINFO"},
    10: {1: "UUID", 2: "BGSTATE", 3: "PID_UUID"},
}


def abi_failure(line):
    if (line.startswith(b"[") and b") = errno " in line and (m := BSD_FAILURE.fullmatch(line))
            and m[1] in BSD_CALLS and (error := ABI_ERRORS.get(int(m[4], 16)))):
        result = m[1].removesuffix(b"_nocancel").decode("ascii") + " " + error
        if m[1] in (b"proc_info", b"proc_info_extended_id"):
            operation = int(m[2], 16)
            result += " " + PROC_QUERIES.get(operation, "other")
            if operation in PROC_FLAVORS:
                result += " " + PROC_FLAVORS[operation].get(int(m[3], 16), "other")
        return result
    return None


MEDIA_TERMS = (b"bag", b"configuration", b"storefront", b"account", b"authentication",
               b"authorization", b"purchase", b"request", b"response", b"network",
               b"connection", b"catalog", b"subscription", b"cache", b"privacy",
               b"timeout", b"timed out", b"certificate", b"download", b"service unavailable",
               b"request cancelled", b"request canceled")
MEDIA_REASONS = (b"failed to fetch hardware info", b"hardware information unavailable",
                 b"mescal failed",
                 b"device not supported", b"missing required parameter",
                 b"invalid country", b"invalid storefront")
MEDIA_REASON = re.compile(rb"(?<![.\w@/-])(?:" + b"|".join(map(re.escape, MEDIA_REASONS)) + rb")\b")
HTTP_STATUS = re.compile(rb"\b(?:http (?:status(?: code)?|response)|statuscode)[ :=]+([45])[0-9]{2}\b")


def media_subjects(line, code):
    """Count fixed terms on the same line as an observed AMS error, regardless of cause."""
    if code not in (b"1", b"11", b"12", b"314"):
        return
    prefix = f"AMS {int(code)} mentions "
    lower = line.lower()
    for term in MEDIA_TERMS:
        if term in lower:
            yield prefix + term.decode("ascii")
    for reason in set(MEDIA_REASON.findall(lower)):
        yield prefix + reason.decode("ascii")
    for category in set(HTTP_STATUS.findall(lower)):
        yield prefix + "HTTP " + category.decode("ascii") + "xx"


def category(name):
    return next((token for token in name.split(".") if token in JOBS), "other")


def job_category(job):
    # A Mach service, its launchd label and the serving process can have
    # three unrelated names. Use only an exact, known executable basename
    # when the label has no match. Never report a guessed endpoint owner.
    label = category(job["Label"])
    if label != "other":
        return label
    program = job.get("Program")
    if program is None:
        args = job.get("ProgramArguments")
        if isinstance(args, list) and args:
            program = args[0]
    if isinstance(program, str) and (name := program.rsplit("/", 1)[-1]) in JOBS:
        return name
    return "other"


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
            label = job_category(job)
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


class ServiceActivity:
    """Read only newly appended launchd records at each UI boundary.

    Running at a boundary, having a registered endpoint and successfully
    handling a request are three different observations. Never output an
    arbitrary identifier, guest path or log message.
    """
    monitored = frozenset("""accountsd appleaccountd akd amsaccountsd
        appstored itunesstored storekitd AppStore devicecheckd jetpackassetd
        apsd trustd locationd fairplayd fairplayd.H2 CommCenter adprivacyd
        symptomsd""".split())
    clients = CLIENTS["store"] | CLIENTS["account"]

    def __init__(self, root):
        self.root = root
        self.original = endpoints(root, "launchd.plist.orig")
        self.current = endpoints(root, "launchd.plist")
        self.positions = {}

    def sample(self, lines, processes):
        counts = Counter()
        folder = self.root / "private/var/log"
        running = sorted(self.monitored.intersection(processes))
        if not folder.is_dir() or not folder.resolve().is_relative_to(self.root.resolve()):
            return running, "log directory unavailable"
        for log in folder.rglob("launchd.log"):
            try:
                if not log.is_file() or log.is_symlink() or not log.resolve().is_relative_to(folder.resolve()):
                    continue
                st = log.stat()
                key = (st.st_dev, st.st_ino)
                start = self.positions.get(key, 0)
                if start > st.st_size:
                    start = 0
                    counts["truncated"] += 1
                self.positions[key] = st.st_size
                counts["files"] += 1
                for line in lines(log, start, st.st_size):
                    match = LOOKUP.search(line)
                    if not match or match[2] not in self.clients:
                        continue
                    client = match[2].decode("ascii")
                    service = classify(match[1].decode("ascii"), self.original, self.current)
                    counts[f"{client} to {service}"] += 1
            except OSError:
                counts["unreadable"] += 1
        return running, sorted(counts.items())


def failed_lookups(root, lines, events=None, clients="store"):
    """Count launchd failures separately from references in service errors."""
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
            if b"Domain Code=" not in line or b" fd 1]" in line or b" fd 1:" in line:
                continue
            errors = set()
            for xpc, media, posix in SERVICE_ERRORS.findall(line):
                tag = "" if xpc else "AMS " if media else "POSIX "
                errors.add(tag + (xpc or media or posix).decode("ascii"))
            if not errors:
                continue
            # A service and a client can appear in the same error. Report
            # mentions separately, without attributing causation to either.
            labels = {classify(s.rstrip(b".").decode("ascii"), original, current)
                      for s in SERVICE.findall(line)}
            for code in errors:
                for label in labels or {"unspecified"}:
                    counts[code + " mentions " + label] += 1
    return sorted(counts.items()) or "launchd log unavailable"
