// SPDX-License-Identifier: GPL-3.0-or-later

// Synthetic route records; exercise the real production NET_RT_DUMP serializer.
#include <arpa/inet.h>
#include <initializer_list>
#include <cstdio>
#include <cstring>
#include <sys/socket.h>
#include <unistd.h>
#include "../../kernel/network_route.h"
#include "../../kernel/wifi.h"
#include "../../kernel/proc.h"
#include "../../kernel/trap.h"
#include "../../guest/dns/route_lease.h"
namespace idroid::wifi {
CarPlayLink active;
CarPlayLink carplay_link() { return active; }
bool enabled() { return false; }
bool powered() { return false; }
bool associated() { return false; }
bool control_plane() { return false; }
}
namespace idroid::proc { int32_t self_pid() { return 1; } Transfers& transfers() { static Transfers value{}; return value; } }
namespace idroid::path { const char* root() { return "/"; } size_t root_len() { return 1; } }
namespace idroid::trap {
static NetworkRoute fixture;
NetworkRoute network_route() { return fixture; }
uint32_t net_guest_ifindex_to_host(uint32_t) { return 0; }
uint32_t net_host_ifindex_to_guest(uint32_t) { return 0; }
bool net_loopback(const sockaddr_storage&) { return false; }
bool net_multipath(int) { return false; }
bool copy_in(void* dst, uint64_t src, size_t n) { memcpy(dst, reinterpret_cast<void*>(src), n); return true; }
bool copy_out(uint64_t dst, const void* src, size_t n) { memcpy(reinterpret_cast<void*>(dst), src, n); return true; }
Sys net_mib(const int*, unsigned, uint64_t, uint64_t);
bool net_ioctl(int, uint32_t, uint64_t, Sys*);
}
int main() {
  using namespace idroid::trap;
  fixture.addr = 1; fixture.mask = 0xffffff; fixture.published = true; fixture.flags = 0x0864;
  int name[] = {4,17,0,2,1,0};
  unsigned char bytes[512] = {};
  auto dump = [&] {
    uint64_t size = sizeof bytes;
    auto result = net_mib(name, 6, reinterpret_cast<uint64_t>(bytes), reinterpret_cast<uint64_t>(&size));
    return result.err ? UINT64_MAX : size;
  };
  if (!fixture.routed() || dump() != 0) {
    fprintf(stderr, "NET_RT_DUMP published nondefault omitted: FAILED\n"); return 1;
  }
  fixture.flags |= 1;
  if (!fixture.routed() || dump() != 144 || bytes[2] != 5 || bytes[3] != 4) return 2;
  fixture.addr = 0;
  if (fixture.routed() || dump() != 0) return 3;
  // CarPlay is an extra local address for the sender. Both copies of
  // getifaddrs see it, but NET_RT_DUMP and the default address stay intact.
  using idroid::wifi::active;
  active = {htonl(0xc0a80132), htonl(0xffffff00), htonl(0xc0a80116), 1};
  if (dump() != 0) return 4;
  fixture.addr = htonl(0x0a000002);
  if (dump() != 144) return 5;
  if (NetworkRoute::effective_mtu(-1) != 1500 || NetworkRoute::effective_mtu(0) != 1500 ||
      NetworkRoute::effective_mtu(9000) != 1500 || NetworkRoute::effective_mtu(1380) != 1380) return 10;
  fixture.mtu = 1380;
  uint32_t addr, mask;
  if (!net_en0_ipv4(&addr, &mask) || addr != fixture.addr || mask != fixture.mask) return 6;
  for (int op : {3, 6}) {
    int list[] = {4, 17, 0, 2, op, 4};
    size_t first = (op == 3 ? 112 : 160) + 24;
    auto addresses = [&] {
      uint64_t size = sizeof bytes;
      auto r = net_mib(list, 6, reinterpret_cast<uint64_t>(bytes), reinterpret_cast<uint64_t>(&size));
      return r.err ? UINT64_MAX : size;
    };
    if (addresses() != first + 2 * 68 || memcmp(bytes + first + 40, &active.local, 4) ||
        memcmp(bytes + first + 24, &active.mask, 4) || memcmp(bytes + first + 108, &fixture.addr, 4)) return 7;
    if (memcmp(bytes + (op == 3 ? 24 : 40), &fixture.mtu, 4)) return 11;
    uint32_t old = fixture.addr;
    fixture.addr = active.local;
    if (addresses() != first + 68) return 8;
    fixture.addr = old;
    active.mdns_responder = true;
    if (addresses() != first + 68 || memcmp(bytes + first + 40, &active.local, 4)) return 9;
    active.mdns_responder = false;
  }
  active = {};
  int mib[] = {4, 18, 0, 2, 4, 1};
  uint64_t size = sizeof bytes;
  if (net_mib(mib, 6, reinterpret_cast<uint64_t>(bytes), reinterpret_cast<uint64_t>(&size)).err ||
      size != 180 || memcmp(bytes + 60, &fixture.mtu, 4)) return 12;
  int fd = socket(AF_INET, SOCK_DGRAM, 0);
  auto mtu = [&](const char* name, uint32_t request) {
    struct { char name[16]; uint32_t data[8]; } req{};
    strcpy(req.name, name);
    Sys r{};
    return fd != -1 && net_ioctl(fd, request, reinterpret_cast<uint64_t>(&req), &r) && !r.err ? req.data[0] : 0u;
  };
  if (mtu("en0", 0xc0206933u) != fixture.mtu || mtu("en0", 0xc0206944u) != fixture.mtu ||
      mtu("lo0", 0xc0206933u) != 16384) return 13;
  fixture.mtu = 1200;
  if (mtu("en0", 0xc030694cu) != 1280 || mtu("en0", 0xc0206933u) != fixture.mtu) return 14;
  fixture = {};
  fixture.published = fixture.ipv6 = true;
  fixture.flags = 0x81;
  fixture.native6.source = {0x20, 1, 0xd, 0xb8, 1, 2, 3, 4, 5};
  fixture.native6.prefix = 61;
  fixture.native6.gateway = {0xfe, 0x80};
  fixture.native6.gateway[15] = 1;
  if (!fixture.routed() || dump() != 0 || !(mtu("en0", 0xc0206911u) & 1)) return 15;
  name[3] = 30;
  if (dump() != 176 || bytes[93] != 30 || bytes[121] != 30 || bytes[149] != 30 ||
      memcmp(bytes + 128, fixture.native6.gateway.data(), 16) || bytes[144] != 4) return 16;
  fixture.addr = htonl(0x0a000002);
  fixture.mask = htonl(0xffffff00);
  name[3] = 0;
  fixture.gateway = htonl(0x0a000001);
  name[4] = kNetRtFlags;
  name[5] = kRtfUp;
  constexpr size_t v4 = 140, v6 = 176;
  const size_t both = dump();
  if (both != v4 + v6 || bytes[93] != 2 || bytes[v4 + 93] != 30) return 19;
  Lease lease{};
  lease.addr.s_addr = fixture.addr;
  memcpy(&lease.addr6, fixture.native6.source.data(), 16);
  lease.prefix6 = 61;
  if (lease_routes(&lease, 4, bytes, both) != 1 || lease.router.s_addr != fixture.gateway ||
      memcmp(&lease.router6, fixture.native6.gateway.data(), 16) ||
      memcmp(&lease.addr6, fixture.native6.source.data(), 16) || lease.prefix6 != 61) return 21;
  // The guest service must see both defaults in either order. A failed
  // sysctl snapshot must not clear the secondary family by accident.
  uint8_t reversed[v4 + v6];
  memcpy(reversed, bytes + v4, v6);
  memcpy(reversed + v6, bytes, v4);
  lease.router.s_addr = 0;
  lease.router6 = {};
  if (lease_routes(&lease, 4, reversed, both) != 1 || lease.router.s_addr != fixture.gateway ||
      memcmp(&lease.router6, fixture.native6.gateway.data(), 16)) return 22;
  for (size_t n = 1; n < both; ++n) {
    if (n != v4 && lease_routes(&lease, 4, bytes, n) != -1) return 23;
  }
  reversed[92] = 255;
  if (lease_routes(&lease, 4, reversed, both) != -1 || lease.prefix6 != 61 ||
      memcmp(&lease.router6, fixture.native6.gateway.data(), 16)) return 24;
  Lease other = lease;
  if (lease_routes(&other, 5, bytes, both) != 1 || other.router.s_addr ||
      !IN6_IS_ADDR_UNSPECIFIED(&other.addr6) || other.prefix6 != 0) return 25;
  fixture.flags &= ~1u;
  if (dump() != 176 || bytes[93] != 30 || lease_routes(&lease, 4, bytes, 176) != 1 ||
      lease.router.s_addr || lease.prefix6 != 61) return 20;
  fixture.addr = 0;
  fixture.flags |= 1;
  name[3] = 30;
  fixture.native6.gateway = {};
  if (dump() != 168 || (bytes[8] & 2) || bytes[121] != 18 || bytes[122] != 4) return 17;
  lease.addr.s_addr = 0;
  if (lease_routes(&lease, 4, bytes, 168) != 1 || !IN6_IS_ADDR_UNSPECIFIED(&lease.router6) ||
      lease.prefix6 != 61 || lease_routes(&lease, 4, nullptr, 0) != 0) return 26;
  for (int op : {3, 6}) {
    const size_t start = (op == 3 ? 112 : 160) + 24;
    name[4] = op;
    name[5] = 4;
    if (dump() != start + 76 || !(bytes[8] & 1) || bytes[start + 3] != 12 ||
        bytes[start + 35] != 0xf8 || bytes[start + 36] != 0 || bytes[start + 49] != 30 ||
        memcmp(bytes + start + 56, fixture.native6.source.data(), 16)) return 18;
  }
  close(fd);
  puts("route interface replay: default and scoped addresses ok");
}
