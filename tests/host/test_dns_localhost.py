# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the daemon's UDP replies with a counting Android resolver substitute."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class LocalhostTest(unittest.TestCase):
    def test_disposable_lookup_categories_require_exact_names_or_label_boundaries(self):
        code = r"""
#include <assert.h>
#define SESSION_DNS_HOST_TEST
#include "SessionDns.c"
int main(void) {
    assert(sessionDnsClient("/Applications/AppStore.app/AppStore") == 'I');
    assert(sessionDnsClient("/Example/AppFinder.app/AppFinder") == 'F');
    assert(!sessionDnsClient("/Example/AppFinder.app/AppFinderExtra"));
    assert(sessionDnsClient("/usr/libexec/appstored") == 'S');
    assert(sessionDnsClient("/usr/libexec/nsurlsessiond") == 'N');
    assert(sessionDnsClient("/usr/libexec/idroid-installd") == 'P');
    assert(!sessionDnsClient("/private/AppStoreExtra"));
    assert(sessionDnsClient("") == '?');
    assert(idroidDnsGroup("apps.apple.com.") == 'p');
    assert(idroidDnsGroup("itunes.apple.com") == 'l');
    assert(idroidDnsGroup("rss.marketingtools.apple.com.") == 'r');
    assert(idroidDnsGroup("rss.marketingtools.apple.com.invalid") == 'x');
    assert(idroidDnsGroup("testflight.apple.com") == 't');
    assert(idroidDnsGroup("GSA.APPLE.COM.") == 'a');
    assert(idroidDnsGroup("amp-api-edge.apps.apple.com") == 'c');
    assert(idroidDnsGroup("otherapps.apple.com") == 'o');
    assert(idroidDnsGroup("a.itunes.apple.com") == 'i');
    assert(idroidDnsGroup("art.mzstatic.com") == 'm');
    assert(idroidDnsGroup("otherapple.com") == 'x');
    assert(idroidDnsGroup("apps.apple.com.example.org") == 'x');
    assert(idroidDnsGroup("") == 'x');
}
"""
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "dns-session"
            source = Path(__file__).resolve().parents[1] / "sideload"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Werror", "-I", source, "-x", "c", "-", "-o", exe],
                           input=code, text=True, check=True)
            subprocess.run([exe], check=True, timeout=5)

    @unittest.skipUnless(sys.platform == "darwin", "requires XPC and CoreFoundation")
    def test_xpc_escaped_label(self):
        # Keep the production XPC handler. Substitute the Android resolver and
        # capture its asynchronous result without publishing a Mach service.
        code = r"""
#include <assert.h>
#include <errno.h>
#include <stdbool.h>
#include <string.h>
#include <sys/sysctl.h>
#include <xpc/xpc.h>
#include <arpa/inet.h>
#include "../../kernel/host_resolution.h"
static int calls;
static bool dual;
static dispatch_semaphore_t ready;
static xpc_object_t results;
static int lookup(const char *key, void *out, size_t *len, void *name, size_t n) {
    ++calls;
    if (dual) {
        struct IdroidDnsAddresses *a = out;
        assert(!strcmp(key, "net.idroid.resolve") && *len == sizeof *a);
        a->n4=1;
        a->n6=1;
        assert(inet_pton(AF_INET6, "2001:db8::8", a->v6[0]) == 1);
        assert(inet_pton(AF_INET, "192.0.2.8", a->v4) == 1);
        return 0;
    }
    assert(!strcmp(key, "net.idroid.resolve4"));
    errno = EINVAL;
    return -1;
}
static void capture(xpc_connection_t peer, xpc_object_t event) {
    xpc_object_t records = xpc_dictionary_get_value(event, "results");
    if (!records) return;
    results = xpc_retain(records);
    dispatch_semaphore_signal(ready);
}
#define sysctlbyname lookup
#define xpc_connection_send_message capture
#define main service_main
#include "idroid-dns.c"
#undef main
static void check(const char *host, bool local) {
    calls = 0;
    xpc_object_t peer = xpc_dictionary_create(NULL, NULL, 0);
    xpc_object_t request = xpc_dictionary_create(NULL, NULL, 0);
    xpc_object_t params = xpc_dictionary_create(NULL, NULL, 0);
    xpc_dictionary_set_string(request, "command", "getaddrinfo");
    xpc_dictionary_set_string(params, "hostname", host);
    xpc_dictionary_set_value(request, "params", params);
    answer((xpc_connection_t)peer, request);
    assert(!dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC)));
    assert(calls == !local && xpc_array_get_count(results) == 2);
    int seen = 0;
    for (size_t i = 0; i < 2; ++i) {
        xpc_object_t rr = xpc_array_get_value(results, i);
        int type = xpc_dictionary_get_uint64(rr, "rtype");
        assert(type == 1 || type == 28);
        seen |= type == 1 ? 1 : 2;
        size_t len;
        const void *data = xpc_dictionary_get_data(rr, "rdata", &len);
        assert(xpc_dictionary_get_int64(rr, "error") == (local || dual ? 0 : -65554));
        if (!local && dual) {
            uint8_t addr[16];
            assert(inet_pton(type == 1 ? AF_INET : AF_INET6, type == 1 ? "192.0.2.8" : "2001:db8::8", addr) == 1);
            assert(len == (type == 1 ? 4 : 16) && !memcmp(data, addr, len));
        }
        else if (!local) assert(!len);
        else if (type == 1) assert(len == 4 && !memcmp(data, "\177\0\0\1", 4));
        else assert(len == 16 && !memcmp(data, &in6addr_loopback, 16));
    }
    assert(seen == 3);
    xpc_release(results);
    xpc_release(params);
    xpc_release(request);
    xpc_release(peer);
}
int main(void) {
    ready = dispatch_semaphore_create(0);
    check("app.LOCALHOST.", true);
    check("app\\.localhost", false);
    check("notlocalhost", false);
    const uint8_t path[9]={7,4,0,0,0,0x2c,0,0,0};
    observe_path(path, sizeof path);
    dual = true;
    check("dual.test", false);
    check("localhost", true);
    dispatch_release(ready);
}
"""
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "dns-xpc"
            dns = Path(__file__).resolve().parents[2] / "guest/dns"
            subprocess.run(["cc", "-fblocks", "-I", dns, "-framework", "CoreFoundation",
                            "-framework", "SystemConfiguration", "-x", "c", "-", "-o", exe],
                           input=code, text=True, check=True)
            subprocess.run([exe], check=True, timeout=10)

    def test_loopback_and_label_boundaries(self):
        dns = Path(__file__).resolve().parents[2] / "guest/dns"
        src = (dns / "idroid-dns.c").read_text()
        helpers = src[src.index("enum { kTypeA ="):src.index("static void answer(")]
        udp = src[src.index("enum { kDnsHeader ="):src.index("static int serve_queries(void) {")]
        code = r"""
#include <arpa/inet.h>
#include <assert.h>
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <strings.h>
#include "../../kernel/host_resolution.h"
static int calls;
static int response_mode;
static int lookup(const char *key, void *out, size_t *len, void *name, size_t n) {
    ++calls;
    if (!strcmp(key, "net.idroid.resolve")) {
        struct IdroidDnsAddresses *a = out;
        assert(*len == sizeof *a);
        if (response_mode==1) { errno=ENOENT; return -1; }
        if (response_mode==2) { errno=EACCES; return -1; }
        if (response_mode==3) return 0;
        a->n4=1;
        a->n6=response_mode==4 ? 17 : 1;
        if (response_mode==5) --*len;
        assert(inet_pton(AF_INET6, "2001:db8::40", a->v6[0]) == 1);
        a->v4[0]=htonl(0xc000020b);
        return 0;
    }
    assert(!strcmp(key, "net.idroid.resolve4") && *len >= 4);
    uint32_t ip = htonl(0xc000020b);
    memcpy(out, &ip, 4);
    *len = 4;
    return 0;
}
static unsigned char response[512];
static size_t size;
#define sysctlbyname lookup
#define sendto(fd, buf, len, flags, addr, n) memcpy(response, buf, size = (len))
""" + helpers + udp + r"""
static void check(const char *labels, int type, const char *expected, int lookups) {
    struct Query q = {.len = 12};
    q.packet[5] = 1;
    memcpy(q.packet + q.len, labels, strlen(labels) + 1);
    q.len += strlen(labels) + 1;
    q.packet[q.len + 1] = type;
    q.packet[q.len + 3] = 1;
    q.len += 4;
    calls = size = 0;
    reply(&q);
    assert(calls == lookups && size >= q.len && !(response[3] & 15));
    assert(response[7] == (expected != NULL));
    if (!expected) { assert(size == q.len); return; }
    unsigned char ip[16];
    int len = type == 1 ? 4 : 16;
    assert(inet_pton(type == 1 ? AF_INET : AF_INET6, expected, ip) == 1);
    assert(size == q.len + 12 + len && response[q.len + 3] == type && response[q.len + 11] == len);
    assert(!memcmp(response + q.len + 12, ip, len));
}
static int fwd_calls;
static size_t mock_forward(const uint8_t *q, size_t qlen, uint8_t *out, size_t cap) {
    ++fwd_calls;
    if (qlen < 12 || qlen + 12 > cap) return 0;
    memcpy(out, q, qlen);
    out[2] = 0x81;
    out[3] = 0x80;
    out[7] = 1; // 1 synthetic answer RR
    memset(out + qlen, 0, 12);
    return qlen + 12;
}
int main(void) {
    assert(localhost_name("localhost", 9));
    const char escaped[] = "app\\.localhost";
    assert(!localhost_name(escaped, sizeof escaped - 1));
    check("\011LOCALHOST", 1, "127.0.0.1", 0);
    check("\003app\011localhost", 28, "::1", 0);
    check("\011localhost", 65, NULL, 0);
    check("\014notlocalhost", 1, "192.0.2.11", 1);
    check("\011localhost\007example", 28, NULL, 0);
    // Forward hook must handle non-local SRV (33), TXT (16), and HTTPS (65),
    // but must never run for localhost or A/AAAA queries.
    g_forward_udp = mock_forward;
    fwd_calls = 0;
    check("\011localhost", 33, NULL, 0);
    assert(fwd_calls == 0);
    check("\014notlocalhost", 1, "192.0.2.11", 1);
    assert(fwd_calls == 0);
    for (int t = 0; t < 3; ++t) {
        const int types[3] = {16, 33, 65};
        struct Query fq = {.len = 12};
        fq.packet[0] = 0x12; fq.packet[1] = (uint8_t)(0x30 + t);
        fq.packet[5] = 1;
        const char *lbl = "\004push\005apple\003com";
        memcpy(fq.packet + fq.len, lbl, strlen(lbl) + 1);
        fq.len += strlen(lbl) + 1;
        fq.packet[fq.len + 1] = types[t];
        fq.packet[fq.len + 3] = 1;
        fq.len += 4;
        size = 0;
        reply(&fq);
        assert(size == fq.len + 12 && response[0] == 0x12 && response[7] == 1);
    }
    assert(fwd_calls == 3);
    g_forward_udp = NULL;
    uint8_t tlvs[16]={1,2,0,0,0,0,0,7,4,0,0,0,0x2c};
    observe_path(tlvs, sizeof tlvs);
    check("\003app\011localhost", 28, "::1", 0);
    check("\004dual\004test", 28, "2001:db8::40", 1);
    check("\004dual\004test", 1, "192.0.2.11", 1);
    struct IdroidDnsAddresses a;
    calls=0;
    resolve_host("dual.test", 9, false, false, &a);
    assert(calls==1 && a.n4==1 && a.n6==1);
    for (response_mode=1; response_mode<=5; ++response_mode) {
        calls=0;
        resolve_host("dual.test", 9, false, false, &a);
        assert(!a.n6 && a.n4==(response_mode==1) && calls==1+(response_mode==1));
        check("\004dual\004test", 28, NULL, 1);
    }
    response_mode=0;
    observe_path(tlvs, sizeof tlvs - 1); // truncated flags
    check("\004dual\004test", 28, NULL, 0);
    tlvs[12]=8;
    observe_path(tlvs, sizeof tlvs); // IPv6 bit without SATISFIED
    check("\004dual\004test", 28, NULL, 0);
    tlvs[12]=0x24;
    observe_path(tlvs, sizeof tlvs);
    check("\004dual\004test", 28, NULL, 0);
}
"""
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "dns-localhost"
            subprocess.run(["cc", "-std=c11", "-I", dns, "-x", "c", "-", "-o", exe],
                           input=code, text=True, check=True)
            subprocess.run([exe], check=True, timeout=5)


if __name__ == "__main__":
    unittest.main()
