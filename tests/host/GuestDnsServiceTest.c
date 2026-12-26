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
  struct Lease wifi = {ip("192.0.2.15"), ip("255.255.255.0"), ip("192.0.2.1")};
  struct DnsServers resolvers = {.count = 2, .addrs = {ip("192.0.2.2"), ip("192.0.2.3")}};
  CFDictionaryRef expected = service_state(&wifi, &resolvers);
  CFDictionaryRef original = service_state(&wifi, &resolvers);
  assert(service_matches(expected, ipv4(original), dns(original)));
  assert(!service_matches(expected, NULL, dns(original)));
  assert(!service_matches(expected, ipv4(original), NULL));
  assert(!service_matches(expected, CFSTR("invalid"), dns(original)));
  assert(!service_matches(expected, ipv4(original), kCFBooleanFalse));

  CFMutableDictionaryRef current = CFDictionaryCreateMutableCopy(NULL, 0, ipv4(original));
  CFDictionarySetValue(current, CFSTR("Extra"), CFSTR("unrelated"));
  assert(service_matches(expected, current, dns(original)));
  CFDictionaryRemoveValue(current, CFSTR("Router"));
  assert(!service_matches(expected, current, dns(original)));
  CFDictionarySetValue(current, CFSTR("Router"), CFSTR("192.0.2.254"));
  assert(!service_matches(expected, current, dns(original)));
  CFDictionarySetValue(current, CFSTR("Router"), CFSTR("192.0.2.1"));
  CFDictionarySetValue(current, CFSTR("InterfaceName"), CFSTR("en1"));
  assert(!service_matches(expected, current, dns(original)));
  CFRelease(current);

  struct Lease changed = wifi;
  changed.addr = ip("192.0.2.45");
  CFDictionaryRef stale = service_state(&changed, &resolvers);
  assert(!service_matches(expected, ipv4(stale), dns(stale)));
  CFRelease(stale);
  changed = wifi;
  changed.mask = ip("255.255.0.0");
  stale = service_state(&changed, &resolvers);
  assert(!service_matches(expected, ipv4(stale), dns(stale)));
  CFRelease(stale);

  changed = wifi;
  changed.router.s_addr = 0;
  CFDictionaryRef direct = service_state(&changed, &resolvers);
  assert(service_matches(direct, ipv4(direct), dns(direct)));
  assert(!service_matches(direct, ipv4(original), dns(direct)));
  assert(!service_matches(direct, ipv4(direct), dns(original)));
  assert(!service_matches(expected, ipv4(original), dns(direct)));
  CFRelease(direct);

  resolvers.count = 0;
  CFDictionaryRef private_dns = service_state(&wifi, &resolvers);
  CFArrayRef servers = CFDictionaryGetValue(dns(private_dns), CFSTR("ServerAddresses"));
  assert(CFArrayGetCount(servers) == 1 && CFEqual(CFArrayGetValueAtIndex(servers, 0), CFSTR("127.0.0.1")));
  assert(!service_matches(expected, ipv4(original), dns(private_dns)));
  assert(!service_matches(private_dns, ipv4(original), dns(original)));
  CFRelease(private_dns);
  CFRelease(original);
  CFRelease(expected);
  puts("Guest DNS and IPv4 service recovery passed");
  return 0;
}
