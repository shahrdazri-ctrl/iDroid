// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise stale and partially restored configd records without touching a network.
#include <assert.h>
#include <stdio.h>
#include "../../guest/dns/service_state.h"

static struct in_addr ip(const char* text) {
  struct in_addr value;
  assert(inet_pton(AF_INET, text, &value) == 1);
  return value;
}

static CFDictionaryRef ipv4(CFDictionaryRef state) {
  return CFDictionaryGetValue(state, CFSTR(SERVICE_KEY "IPv4"));
}

static CFDictionaryRef dns(CFDictionaryRef state) {
  return CFDictionaryGetValue(state, CFSTR(SERVICE_KEY "DNS"));
}

int main(void) {
  struct Lease wifi = {.addr = ip("192.0.2.15"), .mask = ip("255.255.255.0"), .router = ip("192.0.2.1")};
  struct DnsServers resolvers = {.count = 2, .addrs = {ip("192.0.2.2"), ip("192.0.2.3")}};
  CFDictionaryRef expected = service_state(&wifi, &resolvers);
  CFDictionaryRef original = service_state(&wifi, &resolvers);
  assert(service_matches(expected, ipv4(original), NULL, dns(original)));
  assert(!service_matches(expected, NULL, NULL, dns(original)));
  assert(!service_matches(expected, ipv4(original), NULL, NULL));
  assert(!service_matches(expected, CFSTR("invalid"), NULL, dns(original)));
  assert(!service_matches(expected, ipv4(original), NULL, kCFBooleanFalse));

  CFMutableDictionaryRef current = CFDictionaryCreateMutableCopy(NULL, 0, ipv4(original));
  CFDictionarySetValue(current, CFSTR("Extra"), CFSTR("unrelated"));
  assert(service_matches(expected, current, NULL, dns(original)));
  CFDictionaryRemoveValue(current, CFSTR("Router"));
  assert(!service_matches(expected, current, NULL, dns(original)));
  CFDictionarySetValue(current, CFSTR("Router"), CFSTR("192.0.2.254"));
  assert(!service_matches(expected, current, NULL, dns(original)));
  CFDictionarySetValue(current, CFSTR("Router"), CFSTR("192.0.2.1"));
  CFDictionarySetValue(current, CFSTR("InterfaceName"), CFSTR("en1"));
  assert(!service_matches(expected, current, NULL, dns(original)));
  CFRelease(current);

  struct Lease changed = wifi;
  changed.addr = ip("192.0.2.45");
  CFDictionaryRef stale = service_state(&changed, &resolvers);
  assert(!service_matches(expected, ipv4(stale), NULL, dns(stale)));
  CFRelease(stale);
  changed = wifi;
  changed.mask = ip("255.255.0.0");
  stale = service_state(&changed, &resolvers);
  assert(!service_matches(expected, ipv4(stale), NULL, dns(stale)));
  CFRelease(stale);

  changed = wifi;
  changed.router.s_addr = 0;
  CFDictionaryRef direct = service_state(&changed, &resolvers);
  assert(service_matches(direct, ipv4(direct), NULL, dns(direct)));
  assert(!service_matches(direct, ipv4(original), NULL, dns(direct)));
  assert(!service_matches(direct, ipv4(direct), NULL, dns(original)));
  assert(!service_matches(expected, ipv4(original), NULL, dns(direct)));
  CFRelease(direct);

  struct Lease native = {0};
  struct in6_addr mask;
  assert(inet_pton(AF_INET6, "2001:db8:1::3", &native.addr6) == 1);
  assert(inet_pton(AF_INET6, "fe80::1", &native.router6) == 1);
  assert(inet_pton(AF_INET6, "ffff:ffff:ffff:fff8::", &mask) == 1);
  native.prefix6 = prefix_length6(&mask);
  assert(native.prefix6 == 61);
  struct Lease empty = native;
  assert(lease_routes(&empty, 4, NULL, 0) == 0 && !empty.prefix6 && IN6_IS_ADDR_UNSPECIFIED(&empty.addr6));
  mask.s6_addr[15] = 1;
  assert(prefix_length6(&mask) == -1);
  CFDictionaryRef mobile = service_state(&native, &resolvers);
  CFDictionaryRef ipv6 = CFDictionaryGetValue(mobile, CFSTR(SERVICE_KEY "IPv6"));
  assert(ipv6 && !ipv4(mobile) && service_matches(mobile, NULL, ipv6, dns(mobile)));
  assert(!service_matches(mobile, ipv4(original), ipv6, dns(mobile)));
  assert(!service_matches(expected, ipv4(original), ipv6, dns(original)));
  assert(CFEqual(CFDictionaryGetValue(ipv6, CFSTR("Router")), CFSTR("fe80::1")));
  CFArrayRef ips = CFDictionaryGetValue(ipv6, CFSTR("Addresses"));
  assert(CFEqual(CFArrayGetValueAtIndex(ips, 0), CFSTR("2001:db8:1::3")));
  CFArrayRef lengths = CFDictionaryGetValue(ipv6, CFSTR("PrefixLength"));
  int prefix = 0;
  assert(CFNumberGetValue(CFArrayGetValueAtIndex(lengths, 0), kCFNumberIntType, &prefix) && prefix == 61);
  CFArrayRef relay = CFDictionaryGetValue(dns(mobile), CFSTR("ServerAddresses"));
  assert(CFArrayGetCount(relay) == 1 && CFEqual(CFArrayGetValueAtIndex(relay, 0), CFSTR("127.0.0.1")));
  struct Lease dual = native;
  dual.addr = wifi.addr;
  dual.mask = wifi.mask;
  dual.router = wifi.router;
  CFDictionaryRef combined = service_state(&dual, &resolvers);
  assert(CFDictionaryGetCount(combined) == 3);
  assert(service_matches(combined, ipv4(original), ipv6, dns(original)));
  assert(!service_matches(combined, ipv4(original), NULL, dns(original)));
  assert(!service_matches(combined, NULL, ipv6, dns(original)));
  assert(!service_matches(combined, ipv4(original), ipv6, dns(mobile)));
  struct DnsServers no_plaintext = {0};
  CFDictionaryRef dual_private = service_state(&dual, &no_plaintext);
  assert(service_matches(dual_private, ipv4(original), ipv6, dns(mobile)));
  assert(!service_matches(dual_private, ipv4(original), ipv6, dns(original)));
  CFRelease(dual_private);
  dual.router.s_addr = 0;
  CFDictionaryRef routed6 = service_state(&dual, &resolvers);
  assert(!CFDictionaryContainsKey(dns(routed6), CFSTR("SupplementalMatchDomains")));
  assert(!service_matches(combined, ipv4(routed6), ipv6, dns(routed6)));
  dual.router6 = (struct in6_addr)IN6ADDR_ANY_INIT;
  CFDictionaryRef dual_direct = service_state(&dual, &resolvers);
  assert(CFDictionaryContainsKey(dns(dual_direct), CFSTR("SupplementalMatchDomains")));
  assert(!service_matches(routed6, ipv4(dual_direct), CFDictionaryGetValue(dual_direct, CFSTR(SERVICE_KEY "IPv6")),
                          dns(dual_direct)));
  CFRelease(dual_direct);
  CFRelease(routed6);
  CFRelease(combined);
  native.prefix6 = 64;
  CFDictionaryRef resized = service_state(&native, &resolvers);
  assert(!service_matches(resized, NULL, ipv6, dns(mobile)));
  CFRelease(resized);
  native.router6 = (struct in6_addr)IN6ADDR_ANY_INIT;
  CFDictionaryRef cellular = service_state(&native, &resolvers);
  assert(CFDictionaryContainsKey(dns(cellular), CFSTR("SupplementalMatchDomains")));
  CFRelease(cellular);
  CFRelease(mobile);

  resolvers.count = 0;
  CFDictionaryRef private_dns = service_state(&wifi, &resolvers);
  CFArrayRef servers = CFDictionaryGetValue(dns(private_dns), CFSTR("ServerAddresses"));
  assert(CFArrayGetCount(servers) == 1 && CFEqual(CFArrayGetValueAtIndex(servers, 0), CFSTR("127.0.0.1")));
  assert(!service_matches(expected, ipv4(original), NULL, dns(private_dns)));
  assert(!service_matches(private_dns, ipv4(original), NULL, dns(original)));
  CFRelease(private_dns);
  CFRelease(original);
  CFRelease(expected);
  puts("Guest DNS, IPv4 and IPv6 service recovery passed");
  return 0;
}
