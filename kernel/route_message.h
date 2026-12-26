// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Darwin arm64 routing records, per XNU bsd/net/{if,if_var,if_dl,route}.h.
// Use the same layouts for routing table reads and PF_ROUTE notifications.
#include <cstdint>
#include <cstring>
#include <vector>

namespace idroid::trap::route_message {
inline void put_sin(uint8_t* dst, uint32_t ip) {
  memset(dst, 0, 16);
  dst[0] = 16;
  dst[1] = 2;  // Darwin AF_INET
  memcpy(dst + 4, &ip, 4);
}

inline void ipv4(std::vector<uint8_t>& out, uint8_t type, uint16_t index,
                 uint32_t ip_be, uint32_t mask_be, bool has_brd) {
  // RTM_NEWADDR or RTM_DELADDR: ifa_msghdr then its sockaddrs in RTA bit order.
  // configd reads the destination on loopback as well as the broadcast
  // address on Ethernet. Both occupy the RTA_BRD slot in RTM_NEWADDR.
  constexpr size_t amsg_len = 20 + 3 * 16;
  size_t abase = out.size();
  out.resize(abase + amsg_len, 0);
  uint8_t* a = out.data() + abase;
  uint16_t alen16 = static_cast<uint16_t>(amsg_len);
  memcpy(a + 0, &alen16, 2);
  a[2] = 5;     // RTM_VERSION
  a[3] = type;
  int32_t aaddrs = 0x04 | 0x20 | 0x80;  // RTA_NETMASK | RTA_IFA | RTA_BRD
  memcpy(a + 4, &aaddrs, 4);
  int32_t aflags = 0;
  memcpy(a + 8, &aflags, 4);
  memcpy(a + 12, &index, 2);
  put_sin(a + 20, mask_be);
  put_sin(a + 36, ip_be);
  put_sin(a + 52, has_brd ? ip_be | ~mask_be : ip_be);
}

inline void put_sin6(uint8_t* dst, const uint8_t* addr, uint32_t index) {
  memset(dst, 0, 28);
  dst[0] = 28;
  dst[1] = 30;  // Darwin AF_INET6
  if (!addr) return;
  memcpy(dst + 8, addr, 16);
  if (addr[0] == 0xfe && (addr[1] & 0xc0) == 0x80) memcpy(dst + 24, &index, 4);
}

inline void ipv6(std::vector<uint8_t>& out, uint8_t type, uint16_t index,
                 const uint8_t* ip, const uint8_t* mask) {
  const uint16_t len = 20 + 2 * 28;
  const size_t base = out.size();
  out.resize(base + len, 0);
  uint8_t* a = out.data() + base;
  memcpy(a, &len, 2);
  a[2] = 5;
  a[3] = type;
  int32_t addrs = 0x04 | 0x20;  // RTA_NETMASK | RTA_IFA
  memcpy(a + 4, &addrs, 4);
  memcpy(a + 12, &index, 2);
  put_sin6(a + 20, mask, 0);
  put_sin6(a + 48, ip, index);
}

// The caller can add interface statistics to the returned if_data.
inline uint8_t* interface(std::vector<uint8_t>& out, bool v2, uint16_t index, const char* ifname,
                          uint8_t iftype, int32_t flags, uint32_t mtu, const uint8_t* mac, uint8_t mac_len) {
  // Darwin arm64 ABI: if_msghdr (112B) or if_msghdr2 (160B) followed by 24B sockaddr_dl.
  const size_t hdr_len = v2 ? 160 : 112;
  const size_t sdl_len = 24;
  const size_t msg_len = hdr_len + sdl_len;
  size_t base = out.size();
  out.resize(base + msg_len, 0);
  uint8_t* m = out.data() + base;
  uint16_t msglen16 = static_cast<uint16_t>(msg_len);
  memcpy(m + 0, &msglen16, 2);
  m[2] = 5;                       // RTM_VERSION
  m[3] = v2 ? 0x12 : 0x0e;        // RTM_IFINFO2 / RTM_IFINFO
  int32_t addrs = 0x10;           // RTA_IFP
  memcpy(m + 4, &addrs, 4);
  memcpy(m + 8, &flags, 4);
  memcpy(m + 12, &index, 2);
  // if_data sits at offset 16 (RTM_IFINFO) or offset 32 (RTM_IFINFO2).
  uint8_t* id = m + (v2 ? 32 : 16);
  id[0] = iftype;                 // ifi_type
  id[3] = mac_len;                // ifi_addrlen
  id[4] = mac_len ? 14 : 0;       // ifi_hdrlen
  memcpy(id + 8, &mtu, 4);        // ifi_mtu
  // sockaddr_dl (AF_LINK = 18), padded to 24 bytes (divisible by both 4 and 8).
  uint8_t* sdl = m + hdr_len;
  size_t nlen = strlen(ifname);
  sdl[0] = static_cast<uint8_t>(sdl_len);
  sdl[1] = 18;  // AF_LINK
  memcpy(sdl + 2, &index, 2);
  sdl[4] = iftype;
  sdl[5] = static_cast<uint8_t>(nlen);
  sdl[6] = mac_len;
  sdl[7] = 0;
  memcpy(sdl + 8, ifname, nlen);
  if (mac && mac_len) memcpy(sdl + 8 + nlen, mac, mac_len);
  return id;
}

inline int32_t flags(uint32_t gateway) {
  return 0x1 | 0x40 | 0x800 | (gateway ? 0x2 : 0);  // UP, DONE, STATIC, [GATEWAY]
}

inline void append_default(std::vector<uint8_t>& out, uint8_t type, uint32_t gateway, const uint8_t* gateway6) {
  constexpr uint8_t zero[16]{};
  const bool via = gateway6 ? memcmp(gateway6, zero, sizeof zero) != 0 : gateway != 0;
  const int32_t route_flags = flags(via);
  constexpr size_t kHdrLen = 92;
  const size_t iplen = gateway6 ? 28 : 16;
  const size_t gwlen = via ? iplen : 20;  // sockaddr_in[6] or sockaddr_dl
  uint16_t msglen16 = static_cast<uint16_t>(kHdrLen + 2 * iplen + gwlen);
  size_t base = out.size();
  out.resize(base + msglen16, 0);
  uint8_t* m = out.data() + base;
  memcpy(m + 0, &msglen16, 2);
  m[2] = 5;                             // RTM_VERSION
  m[3] = type;
  uint16_t idx = 4;                     // en0
  memcpy(m + 4, &idx, 2);
  memcpy(m + 8, &route_flags, 4);
  int32_t addrs = 0x1 | 0x2 | 0x4;      // RTA_DST | RTA_GATEWAY | RTA_NETMASK
  memcpy(m + 12, &addrs, 4);
  if (type == 0x14) {  // RTM_GET2
    int32_t refcnt = 1;
    memcpy(m + 16, &refcnt, 4);
  }
  uint8_t* gw = m + kHdrLen + iplen;
  if (gateway6) {
    put_sin6(m + kHdrLen, nullptr, 0);
    put_sin6(gw + gwlen, nullptr, 0);
  } else {
    put_sin(m + kHdrLen, 0);
    put_sin(gw + gwlen, 0);
  }
  if (via) {
    if (gateway6) put_sin6(gw, gateway6, idx);
    else put_sin(gw, gateway);
  } else {
    // A direct route names the link in RTA_GATEWAY without RTF_GATEWAY.
    gw[0] = static_cast<uint8_t>(gwlen);
    gw[1] = 18;  // AF_LINK
    memcpy(gw + 2, &idx, 2);
    gw[4] = 6;   // IFT_ETHER
  }
}

inline void default_route(std::vector<uint8_t>& out, uint8_t type, uint32_t gateway) {
  append_default(out, type, gateway, nullptr);
}

inline void default_route6(std::vector<uint8_t>& out, uint8_t type, const uint8_t* gateway) {
  append_default(out, type, 0, gateway);
}
}  // namespace idroid::trap::route_message
