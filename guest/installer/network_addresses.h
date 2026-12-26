// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netdb.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

// Address presence is a separate observation from reachability. A phone
// with only a link-local address has no usable Internet source. Private,
// carrier NAT and IPv6 unique-local addresses are valid on routed links.
static bool diagnosticAddress(const struct sockaddr *sa, size_t size) {
  if (!sa || size < sizeof(*sa)) return false;
  if (sa->sa_family == AF_INET && size >= sizeof(struct sockaddr_in)) {
    uint32_t ip = ntohl(((const struct sockaddr_in *)sa)->sin_addr.s_addr);
    unsigned first = ip >> 24;
    return first && first != 127 && (ip >> 16) != 0xa9fe && first < 224;
  }
  if (sa->sa_family == AF_INET6 && size >= sizeof(struct sockaddr_in6)) {
    const struct in6_addr *ip = &((const struct sockaddr_in6 *)sa)->sin6_addr;
    return !IN6_IS_ADDR_UNSPECIFIED(ip) && !IN6_IS_ADDR_LOOPBACK(ip) &&
           !IN6_IS_ADDR_MULTICAST(ip) && !IN6_IS_ADDR_LINKLOCAL(ip) && !IN6_IS_ADDR_V4MAPPED(ip);
  }
  return false;
}

static bool diagnosticAnswer(const struct addrinfo *answer) {
  for (; answer; answer = answer->ai_next)
    if (diagnosticAddress(answer->ai_addr, answer->ai_addrlen)) return true;
  return false;
}
