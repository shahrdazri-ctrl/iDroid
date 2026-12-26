// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <CoreFoundation/CoreFoundation.h>
#include <arpa/inet.h>
#include <stdbool.h>

#define SERVICE_KEY "State:/Network/Service/dev.idroid.en0/"

struct Lease {
  struct in_addr addr, mask, router;
};

struct DnsServers {
  size_t count;
  struct in_addr addrs[2];  // up to 2 host IPv4 resolvers + 127.0.0.1 fallback (BSD MAXNS = 3)
};

static CFArrayRef one_address(struct in_addr addr) {
  char text[INET_ADDRSTRLEN];
  inet_ntop(AF_INET, &addr, text, sizeof text);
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

// Keep the exact service dictionaries we publish. Checking them in the
// steady state then needs no additional address parsing or CFString creation.
static CFDictionaryRef service_state(const struct Lease* lease, const struct DnsServers* dns_list) {
  CFStringRef ipv4_key = CFSTR(SERVICE_KEY "IPv4"), dns_key = CFSTR(SERVICE_KEY "DNS");
  CFArrayRef addresses = one_address(lease->addr), masks = one_address(lease->mask),
             router = one_address(lease->router), servers = server_addresses(dns_list);
  const void* ipv4_keys[] = {CFSTR("Addresses"), CFSTR("SubnetMasks"), CFSTR("InterfaceName"), CFSTR("Router")};
  const void* ipv4_values[] = {addresses, masks, CFSTR("en0"), CFArrayGetValueAtIndex(router, 0)};
  // Direct links have no router for IPMonitor to elect as primary. Ask
  // configd for a supplemental resolver matching the root domain instead.
  const void* root = CFSTR("");
  CFArrayRef domains = CFArrayCreate(NULL, &root, 1, &kCFTypeArrayCallBacks);
  const void* dns_keys[] = {CFSTR("ServerAddresses"), CFSTR("SupplementalMatchDomains")};
  const void* dns_values[] = {servers, domains};
  CFDictionaryRef ipv4 = dictionary(ipv4_keys, ipv4_values, lease->router.s_addr ? 4 : 3);
  CFDictionaryRef dns = dictionary(dns_keys, dns_values, lease->router.s_addr ? 1 : 2);
  CFRelease(domains);
  const void* keys[] = {ipv4_key, dns_key};
  const void* values[] = {ipv4, dns};
  CFDictionaryRef both = dictionary(keys, values, 2);
  CFRelease(dns);
  CFRelease(ipv4);
  CFRelease(servers);
  CFRelease(router);
  CFRelease(masks);
  CFRelease(addresses);
  return both;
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

static bool service_matches(CFDictionaryRef expected, CFTypeRef ipv4, CFTypeRef dns) {
  if (!expected) return false;
  const CFStringRef address_keys[] = {CFSTR("Addresses"), CFSTR("SubnetMasks"), CFSTR("InterfaceName"),
                                     CFSTR("Router")};
  const CFStringRef resolver_keys[] = {CFSTR("ServerAddresses"), CFSTR("SupplementalMatchDomains")};
  return service_fields(CFDictionaryGetValue(expected, CFSTR(SERVICE_KEY "IPv4")), ipv4,
                        address_keys, sizeof address_keys / sizeof *address_keys) &&
         service_fields(CFDictionaryGetValue(expected, CFSTR(SERVICE_KEY "DNS")), dns,
                        resolver_keys, sizeof resolver_keys / sizeof *resolver_keys);
}
