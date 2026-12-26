// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstdint>
#include <cstring>

namespace idroid::trap {
// IPv6 routes use the exact source address selected by the host.
// A link may have more than one temporary address, even in a single prefix.
struct IPv6Route {
  using Address = std::array<uint8_t, 16>;
  Address source{}, gateway{};
  uint32_t prefix = 0;
  bool operator==(const IPv6Route&) const = default;
  explicit operator bool() const { return source != Address{}; }
  Address mask() const {
    Address value{};
    for (unsigned bit = 0; bit < prefix && bit < 128; ++bit)
      value[bit / 8] |= 128u >> (bit % 8);
    return value;
  }
};

// NetworkLink writes one network-v4 record per IPv4 address. The low bit is
// the original default-route flag. Bits 1..4 and the high 24 bits (ifindex)
// follow tiann/iDroid #1685. Only a matching record can describe this path.
struct NetworkRoute {
  uint32_t addr = 0, mask = 0, gateway = 0;  // network byte order
  uint32_t flags = 0;  // host byte order
  bool published = false;
  // Bit 7 in the Android snapshot is only a hint. Set this after checking
  // the effective IPv6 path, including on stacked cellular links.
  bool ipv6 = false;
  // Virtual Ethernet caps the effective MTU at 1500. A cellular, CLAT or
  // VPN path can be smaller even while the address and gateway are unchanged.
  uint32_t mtu = 1500;
  IPv6Route native6{};
  // Keep this after all original fields for positional route initializers.
  // Only route listeners compare it. Route selection and DNS never use it.
  uint32_t path_generation = 0;
  static constexpr uint32_t effective_mtu(int mtu) {
    return mtu >= 68 && mtu < 1500 ? static_cast<uint32_t>(mtu) : 1500u;
  }
  bool operator==(const NetworkRoute&) const = default;

  // NECP follows the effective UDP route, not full IPv4 prefix coverage.
  // A working default VPN may deliberately exclude multicast/reserved ranges.
  // Saved metadata alone can never bring the path up.
  bool routed() const { return addr != 0 || (ipv6 && native6); }
  // IXN6 uses little-endian words and network-order IPv6 addresses.
  // The caller probes a non-local unicast
  // source and checks the publisher lock before reading these records.
  static constexpr uint32_t v6_magic = 0x364e5849;  // 'IXN6'
  static constexpr size_t v6_record_size = 44;
  bool match_v6(const uint8_t (&entry)[v6_record_size], const IPv6Route::Address& source, bool stacked) {
    auto word = [](const uint8_t* p) {
      return uint32_t(p[3]) << 24 | uint32_t(p[2]) << 16 | uint32_t(p[1]) << 8 | p[0];
    };
    const uint32_t length = word(entry + 20), metadata = word(entry + 40);
    if (word(entry) != v6_magic || length > 128 || (metadata & 0x81) != 0x81 ||
        source == IPv6Route::Address{} || memcmp(entry + 4, source.data(), source.size())) return false;
    // The host replaces the two files separately. Never mix an old VPN,
    // transport, cost or interface with the new one. The v4 default bit
    // is independent of the v6 default. CLAT has no published v4 record.
    if (addr && !stacked && (!published || (flags >> 8) <= 1 || ((flags ^ metadata) & ~1u))) return false;
    native6.source = source;
    native6.prefix = length;
    memcpy(native6.gateway.data(), entry + 24, native6.gateway.size());
    if (!addr || stacked) flags = metadata;
    if (!addr) published = true;
    ipv6 = true;
    return true;
  }
  bool expensive() const { return (flags & 0x60) == 0x60; }  // cost known and metered
  // Keep the Wi-Fi control plane while cellular carries the data path.
  int32_t media(bool wifi_bridge) const {
    return wifi_bridge && functional_type() != 5 ? 0x80 : 0x20;
  }
  uint32_t functional_type() const {  // IFRTYPE_FUNCTIONAL_* in XNU bsd/net/if.h
    if (!(flags & 4)) return 0;
    switch (flags & (2 | 8 | 16)) {
      case 2: return 3;   // Wi-Fi
      case 8: return 5;   // cellular
      case 16: return 2;  // wired
      default: return 0;  // VPN or ambiguous transport
    }
  }
};
NetworkRoute network_route();
}  // namespace idroid::trap
