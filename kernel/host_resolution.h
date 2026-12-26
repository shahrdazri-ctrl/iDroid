// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdint.h>

// net.idroid.resolve: one Android getaddrinfo(AF_UNSPEC) on the default
// network. Native 32-bit counts, network-order addresses. No host pointers.
struct IdroidDnsAddresses {
  uint32_t n4, n6;
  uint32_t v4[16];
  uint8_t v6[16][16];
};
