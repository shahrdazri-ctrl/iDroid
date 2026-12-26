// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <CoreFoundation/CoreFoundation.h>
#include <arpa/inet.h>
#include <stdbool.h>
#include "route_lease.h"

#define SERVICE_KEY "State:/Network/Service/dev.idroid.en0/"

struct DnsServers {
  size_t count;
  struct in_addr addrs[2];  // up to 2 host IPv4 resolvers + 127.0.0.1 fallback (BSD MAXNS = 3)
};

static int prefix_length6(const struct in6_addr* mask) {
  int length = 0;
  for (int bit = 0; bit < 128; ++bit) {
    if (!(mask->s6_addr[bit / 8] & (128 >> (bit % 8)))) continue;
    if (length != bit) return -1;  // non-contiguous masks are invalid
    ++length;
  }
  return length;
}

static CFArrayRef one_prefix(int prefix) {
  CFNumberRef value = CFNumberCreate(NULL, kCFNumberIntType, &prefix);
  CFArrayRef array = CFArrayCreate(NULL, (const void**)&value, 1, &kCFTypeArrayCallBacks);
  CFRelease(value);
  return array;
}

static CFArrayRef one_address(int family, const void* addr) {
  char text[INET6_ADDRSTRLEN];
  inet_ntop(family, addr, text, sizeof text);
  CFStringRef s = CFStringCreateWithCString(NULL, text, kCFStringEncodingUTF8);
  CFArrayRef array = CFArrayCreate(NULL, (const void**)&s, 1, &kCFTypeArrayCallBacks);
  CFRelease(s);
  return array;
}

static CFArrayRef server_addresses(const struct DnsServers* dns) {
  CFStringRef items[3] = {NULL, NULL, NULL};
  CFIndex count = 0;
  char text[INET_ADDRSTRLEN];
  if (dns) {
    for (size_t i = 0; i < dns->count && i < 2; ++i) {
      if (inet_ntop(AF_INET, &dns->addrs[i], text, sizeof text)) {
        CFStringRef s = CFStringCreateWithCString(NULL, text, kCFStringEncodingUTF8);
        if (s) items[count++] = s;
      }
    }
  }
  CFStringRef lo = CFStringCreateWithCString(NULL, "127.0.0.1", kCFStringEncodingUTF8);
  if (lo) items[count++] = lo;
  CFArrayRef array = CFArrayCreate(NULL, (const void**)items, count, &kCFTypeArrayCallBacks);
  for (CFIndex i = 0; i < count; ++i) CFRelease(items[i]);
  return array;
}

static CFDictionaryRef dictionary(const void** keys, const void** values, CFIndex count) {
  return CFDictionaryCreate(NULL, keys, values, count, &kCFTypeDictionaryKeyCallBacks,
                            &kCFTypeDictionaryValueCallBacks);
}

static CFDictionaryRef address_state(const struct Lease* lease, bool v6) {
  const bool via = v6 ? !IN6_IS_ADDR_UNSPECIFIED(&lease->router6) : lease->router.s_addr != 0;
  CFArrayRef addresses = v6 ? one_address(AF_INET6, &lease->addr6) : one_address(AF_INET, &lease->addr);
  CFArrayRef masks = v6 ? one_prefix(lease->prefix6) : one_address(AF_INET, &lease->mask);
  CFArrayRef router = !via ? NULL : v6 ? one_address(AF_INET6, &lease->router6) : one_address(AF_INET, &lease->router);
  const void* ip_keys[] = {CFSTR("Addresses"), v6 ? CFSTR("PrefixLength") : CFSTR("SubnetMasks"),
                           CFSTR("InterfaceName"), CFSTR("Router")};
  const void* ip_values[] = {addresses, masks, CFSTR("en0"), via ? CFArrayGetValueAtIndex(router, 0) : NULL};
  CFDictionaryRef ip = dictionary(ip_keys, ip_values, via ? 4 : 3);
  if (router) CFRelease(router);
  CFRelease(masks);
  CFRelease(addresses);
  return ip;
}

// Keep the exact service dictionaries we publish. Checking them in the
// steady state then needs no additional address parsing or CFString creation.
static CFDictionaryRef service_state(const struct Lease* lease, const struct DnsServers* dns_list) {
  const bool v4 = lease->addr.s_addr != 0;
  const bool v6 = !IN6_IS_ADDR_UNSPECIFIED(&lease->addr6);
  const bool via = (v4 && lease->router.s_addr) || (v6 && !IN6_IS_ADDR_UNSPECIFIED(&lease->router6));
  // Only use the local relay on IPv6-only links. Android owns DNS64 and Private DNS.
  CFArrayRef servers = server_addresses(v4 ? dns_list : NULL);
  // Direct links have no router for IPMonitor to elect as primary. Ask
  // configd for a supplemental resolver matching the root domain instead.
  const void* root = CFSTR("");
  CFArrayRef domains = CFArrayCreate(NULL, &root, 1, &kCFTypeArrayCallBacks);
  const void* dns_keys[] = {CFSTR("ServerAddresses"), CFSTR("SupplementalMatchDomains")};
  const void* dns_values[] = {servers, domains};
  CFDictionaryRef dns = dictionary(dns_keys, dns_values, via ? 1 : 2);
  CFRelease(domains);
  const void* keys[] = {CFSTR(SERVICE_KEY "DNS"), NULL, NULL};
  const void* values[] = {dns, NULL, NULL};
  CFIndex count = 1;
  if (v4) {
    keys[count] = CFSTR(SERVICE_KEY "IPv4");
    values[count++] = address_state(lease, false);
  }
  if (v6) {
    keys[count] = CFSTR(SERVICE_KEY "IPv6");
    values[count++] = address_state(lease, true);
  }
  CFDictionaryRef state = dictionary(keys, values, count);
  for (CFIndex i = 0; i < count; ++i) CFRelease(values[i]);
  CFRelease(servers);
  return state;
}

// Other configd clients may annotate a service. Compare only the properties
// the bridge manages, including the absence of a stale router or match domain.
static bool service_fields(CFDictionaryRef expected, CFTypeRef current, const CFStringRef* keys, size_t n) {
  if (!expected || !current || CFGetTypeID(current) != CFDictionaryGetTypeID()) return false;
  for (size_t i = 0; i < n; ++i) {
    CFTypeRef a = CFDictionaryGetValue(expected, keys[i]);
    CFTypeRef b = CFDictionaryGetValue((CFDictionaryRef)current, keys[i]);
    if (a != b && (!a || !b || !CFEqual(a, b))) return false;
  }
  return true;
}

static bool service_matches(CFDictionaryRef expected, CFTypeRef ipv4, CFTypeRef ipv6, CFTypeRef dns) {
  if (!expected) return false;
  CFDictionaryRef v4 = CFDictionaryGetValue(expected, CFSTR(SERVICE_KEY "IPv4"));
  CFDictionaryRef v6 = CFDictionaryGetValue(expected, CFSTR(SERVICE_KEY "IPv6"));
  const CFStringRef address_keys[] = {CFSTR("Addresses"), CFSTR("SubnetMasks"), CFSTR("PrefixLength"),
                                     CFSTR("InterfaceName"),
                                     CFSTR("Router")};
  const CFStringRef resolver_keys[] = {CFSTR("ServerAddresses"), CFSTR("SupplementalMatchDomains")};
  const size_t n = sizeof address_keys / sizeof *address_keys;
  return (v4 ? service_fields(v4, ipv4, address_keys, n) : !ipv4) &&
         (v6 ? service_fields(v6, ipv6, address_keys, n) : !ipv6) &&
         service_fields(CFDictionaryGetValue(expected, CFSTR(SERVICE_KEY "DNS")), dns,
                        resolver_keys, sizeof resolver_keys / sizeof *resolver_keys);
}
