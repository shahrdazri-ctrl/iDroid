// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <arpa/inet.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

struct Lease {
  struct in_addr addr, mask, router;
  struct in6_addr addr6, router6;
  int prefix6;
};

// Darwin's arm64 NET_RT_FLAGS reply. Also used by the Linux replay of
// ikernel's real routing sysctl, whose host sockaddr types are different.
enum { kNetRtFlags = 2, kRtfUp = 1, kRtfGateway = 2, kRtaxDst = 0, kRtaxGateway = 1, kRtaxMax = 8 };
struct RouteMessage {
  uint16_t msglen;
  uint8_t version, type;
  uint16_t index;
  int32_t flags, addrs, pid, seq, error, use;
  uint32_t inits;
  uint32_t metrics[14];
};
#ifdef __cplusplus
static_assert(sizeof(RouteMessage) == 92);
#else
_Static_assert(sizeof(struct RouteMessage) == 92, "struct rt_msghdr");
#endif

// 1 for a service, 0 for no service, -1 for an incomplete snapshot.
// Commit neither family's gateway on an incomplete read. In particular
// a truncated second record must not withdraw a working IPv6 service.
static int lease_routes(struct Lease* lease, unsigned index, const void* data, size_t size) {
  enum { af_inet = 2, af_inet6 = 30, af_link = 18 };
  const uint8_t* table = (const uint8_t*)data;
  struct in_addr via4 = {0};
  struct in6_addr via6 = IN6ADDR_ANY_INIT;
  bool routed6 = false;
  while (size) {
    struct RouteMessage header;
    if (size < sizeof header) return -1;
    memcpy(&header, table, sizeof header);
    if (header.msglen < sizeof header || header.msglen > size || header.version != 5) return -1;
    const uint8_t* found[kRtaxMax] = {NULL};
    size_t offset = sizeof header;
    for (int bit = 0; bit < kRtaxMax; ++bit) {
      if (!(header.addrs & (1 << bit))) continue;
      if (offset >= header.msglen) return -1;
      const uint8_t* sa = table + offset;
      size_t step = sa[0] ? ((sa[0] + 3u) & ~3u) : 4;
      if (step > header.msglen - offset) return -1;
      if (sa[0] >= 2) found[bit] = sa;
      offset += step;
    }
    table += header.msglen;
    size -= header.msglen;
    const uint8_t* dst = found[kRtaxDst];
    const uint8_t* gw = found[kRtaxGateway];
    if (header.index != index || !(header.flags & kRtfUp) || !dst || !gw) continue;
    const bool via = (header.flags & kRtfGateway) != 0;
    if (dst[1] == af_inet && dst[0] >= 8 && lease->addr.s_addr && via &&
        gw[1] == af_inet && gw[0] >= 8 && !memcmp(dst + 4, "\0\0\0\0", 4)) {
      memcpy(&via4.s_addr, gw + 4, 4);
    } else if (dst[1] == af_inet6 && dst[0] >= 28 && !IN6_IS_ADDR_UNSPECIFIED(&lease->addr6)) {
      struct in6_addr target;
      memcpy(&target, dst + 8, sizeof target);
      if (!IN6_IS_ADDR_UNSPECIFIED(&target)) continue;
      if (via && gw[1] == af_inet6 && gw[0] >= 28) {
        memcpy(&via6, gw + 8, sizeof via6);
      } else if (via || gw[1] != af_link) {
        continue;
      }
      routed6 = true;
    }
  }
  lease->router = via4;
  lease->router6 = via6;
  if (!routed6) {
    memset(&lease->addr6, 0, sizeof lease->addr6);
    lease->prefix6 = 0;
  }
  return lease->addr.s_addr || routed6 ? 1 : 0;
}
