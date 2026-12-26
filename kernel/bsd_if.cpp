// SPDX-License-Identifier: GPL-3.0-or-later

// Interface and routing queries for configd and getifaddrs. Layouts and numbers are
// Darwin arm64's, from XNU bsd/net/{if,if_var,if_mib,if_media,if_dl,route}.h and
// bsd/sys/sockio.h. The single Ethernet interface has the index NECP reports.
#include <arpa/inet.h>
#include <cerrno>
#include <ifaddrs.h>
#include <linux/rtnetlink.h>
#include <net/if.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <vector>

#include "darwin.h"
#include "device_id.h"
#include "path.h"
#include "network_route.h"
#include "route_message.h"
#include "proc.h"
#include "trap.h"
#include "wifi.h"

namespace idroid::trap {
namespace {
namespace d = idroid::darwin;

struct NetIfInfo {
  uint32_t addr = 0, mask = 0, gateway = 0;  // network byte order
  bool has_default = false;
  uint32_t mtu = 1500;
  IPv6Route native6{};
  uint32_t index6 = 0;
};

int en0_flags(const NetIfInfo& info) {
  bool up = info.addr != 0 || info.native6;
  if (!up && wifi::enabled()) up = wifi::powered();
  return up ? 0x8863 : 0x8822;
}

// Without a panel (shell and local targets), ask Linux for this route. A direct
// route, e.g. a cellular link, need not have a gateway. Never guess one from the IP.
uint32_t gateway_to(uint32_t dest, uint32_t src, bool& routed) {
  int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
  if (fd < 0) return 0;
  struct Request {
    nlmsghdr hdr;
    rtmsg rt;
    struct { rtattr attr; uint32_t addr; } dst, from;
  } req{};
  req.hdr.nlmsg_len = sizeof req;
  req.hdr.nlmsg_type = RTM_GETROUTE;
  req.hdr.nlmsg_flags = NLM_F_REQUEST;
  req.rt.rtm_family = AF_INET;
  req.rt.rtm_src_len = req.rt.rtm_dst_len = 32;
  req.dst = {{sizeof req.dst, RTA_DST}, dest};
  req.from = {{sizeof req.from, RTA_SRC}, src};
  sockaddr_nl kernel{};
  kernel.nl_family = AF_NETLINK;
  timeval timeout{0, 50000};
  alignas(nlmsghdr) uint8_t buf[4096];
  ssize_t n = -1;
  if (!setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) &&
      sendto(fd, &req, sizeof req, 0, reinterpret_cast<sockaddr*>(&kernel), sizeof kernel) == sizeof req)
    n = recv(fd, buf, sizeof buf, 0);
  close(fd);
  auto* h = reinterpret_cast<nlmsghdr*>(buf);
  if (n < static_cast<ssize_t>(NLMSG_LENGTH(sizeof(rtmsg))) || h->nlmsg_type != RTM_NEWROUTE ||
      h->nlmsg_len > n || h->nlmsg_len < NLMSG_LENGTH(sizeof(rtmsg))) return 0;
  if (reinterpret_cast<rtmsg*>(NLMSG_DATA(h))->rtm_type != RTN_UNICAST) return 0;
  routed = true;
  int len = static_cast<int>(RTM_PAYLOAD(h));
  for (auto* a = RTM_RTA(NLMSG_DATA(h)); RTA_OK(a, len); a = RTA_NEXT(a, len)) {
    if (a->rta_type == RTA_GATEWAY && RTA_PAYLOAD(a) == 4) {
      uint32_t gw;
      memcpy(&gw, RTA_DATA(a), sizeof gw);
      return gw;
    }
  }
  return 0;
}

// The same effective route as Network.framework's NECP path, including CLAT
// and VPNs. The UDP connect sends no packet.
uint32_t ipv4_source(uint32_t destination, uint32_t* mtu) {
  int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return 0;
  sockaddr_in dest{}, src{};
  dest.sin_family = AF_INET;
  dest.sin_port = htons(80);
  dest.sin_addr.s_addr = destination;
  socklen_t len = sizeof src;
  bool ok = !connect(fd, reinterpret_cast<sockaddr*>(&dest), sizeof dest) &&
            !getsockname(fd, reinterpret_cast<sockaddr*>(&src), &len);
  if (ok && mtu) {
    // Read the effective path on the same socket. An interface lookup can
    // name the physical network behind a VPN or a CLAT translation instead.
    int value = 0;
    len = sizeof value;
    if (!getsockopt(fd, IPPROTO_IP, IP_MTU, &value, &len) && len == sizeof value)
      *mtu = NetworkRoute::effective_mtu(value);
  }
  close(fd);
  return ok ? src.sin_addr.s_addr : 0;
}

NetIfInfo net_if_info() {
  const auto route = network_route();
  if (!route.addr || route.published)
    return {route.addr, route.mask, route.gateway, (route.flags & 1) != 0, route.mtu, route.native6,
            route.native6 ? route.flags >> 8 : 0};
  NetIfInfo info{route.addr};
  info.mtu = route.mtu;
  if (route.native6) {
    info.native6 = route.native6;
    info.index6 = route.flags >> 8;
  }
  const uint32_t dest = htonl(0xc0000201);

  // A stacked CLAT link can supply IPv4 while LinkProperties lists only
  // the parent IPv6 link. Match the actual source on Linux in that case
  // and during handover. Never borrow a different interface's prefix.
  bool found = false;
  ifaddrs* list = nullptr;
  if (!getifaddrs(&list)) {
    for (auto* i = list; i; i = i->ifa_next) {
      if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET || !i->ifa_netmask ||
          reinterpret_cast<sockaddr_in*>(i->ifa_addr)->sin_addr.s_addr != info.addr) continue;
      found = true;
      info.mask = reinterpret_cast<sockaddr_in*>(i->ifa_netmask)->sin_addr.s_addr;
      break;
    }
    freeifaddrs(list);
  }
  if (!found) return {0, 0, 0, false, route.mtu, info.native6, info.index6};
  info.gateway = gateway_to(dest, info.addr, info.has_default);
  return info;
}

Sys read_blob(const void* data, uint64_t len, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return oldp ? Sys::fail(d::EFAULT_) : Sys::ok();
  uint64_t cap = 0;
  if (oldp && !copy_in(&cap, oldlenp, sizeof cap)) return Sys::fail(d::EFAULT_);
  if (!copy_out(oldlenp, &len, sizeof len)) return Sys::fail(d::EFAULT_);
  if (oldp && cap < len) return Sys::fail(d::ENOMEM_);
  if (oldp && len && !copy_out(oldp, data, len)) return Sys::fail(d::EFAULT_);
  return Sys::ok();
}

using route_message::put_sin;

constexpr uint16_t kEn0Index = 4;

struct In6Addr {
  uint8_t addr[16], mask[16];
};

// The IPv6 addresses of the host interface behind en0.
std::vector<In6Addr> en0_ipv6(uint32_t index) {
  std::vector<In6Addr> found;
  const uint32_t host = index > 1 ? index : net_guest_ifindex_to_host(kEn0Index);
  char name[IF_NAMESIZE];
  if (host <= 1 || !if_indextoname(host, name)) return found;
  ifaddrs* list = nullptr;
  if (getifaddrs(&list)) return found;
  for (auto* i = list; i; i = i->ifa_next) {
    if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET6 || !i->ifa_netmask || strcmp(i->ifa_name, name))
      continue;
    In6Addr a;
    memcpy(a.addr, &reinterpret_cast<sockaddr_in6*>(i->ifa_addr)->sin6_addr, 16);
    memcpy(a.mask, &reinterpret_cast<sockaddr_in6*>(i->ifa_netmask)->sin6_addr, 16);
    found.push_back(a);
  }
  freeifaddrs(list);
  return found;
}

// NET_RT_IFLIST (op == 3) and NET_RT_IFLIST2 (op == 6): Darwin arm64 interface
// enumeration for getifaddrs(), if_nameindex(), mDNSResponder, and configd.
void interface_stats(uint8_t* data, bool wide, bool loopback) {
  auto& io = proc::transfers();
  uint64_t ipkts = (loopback ? io.lo_packets_in : io.packets_in).load(std::memory_order_relaxed);
  uint64_t opkts = (loopback ? io.lo_packets_out : io.packets_out).load(std::memory_order_relaxed);
  uint64_t ibytes = (loopback ? io.lo_received : io.received).load(std::memory_order_relaxed);
  uint64_t obytes = (loopback ? io.lo_sent : io.sent).load(std::memory_order_relaxed);
  if (wide) {
    memcpy(data + 24, &ipkts, 8);
    memcpy(data + 40, &opkts, 8);
    memcpy(data + 64, &ibytes, 8);
    memcpy(data + 72, &obytes, 8);
  } else {
    uint32_t ip32 = static_cast<uint32_t>(ipkts);
    uint32_t op32 = static_cast<uint32_t>(opkts);
    uint32_t ib32 = static_cast<uint32_t>(ibytes);
    uint32_t ob32 = static_cast<uint32_t>(obytes);
    memcpy(data + 20, &ip32, 4);
    memcpy(data + 28, &op32, 4);
    memcpy(data + 40, &ib32, 4);
    memcpy(data + 44, &ob32, 4);
  }
}

Sys net_rt_iflist(int af, int op, int idx_filter, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return oldp ? Sys::fail(d::EFAULT_) : Sys::ok();
  const NetIfInfo info = net_if_info();
  const auto link = wifi::carplay_link();
  const uint8_t* en0_mac = device_id::mac_wifi();
  const auto& native = info.native6;
  const auto en0_v6 = (af == 0 || af == 30) ? en0_ipv6(info.index6) : std::vector<In6Addr>{};

  std::vector<uint8_t> out;
  out.reserve(512);
  auto append_ipv4_addr = [&](uint16_t index, uint32_t ip_be, uint32_t mask_be, bool has_brd) {
    route_message::ipv4(out, 0x0c /* RTM_NEWADDR */, index, ip_be, mask_be, has_brd);
  };
  auto append_if = [&](uint16_t index, const char* ifname, uint8_t iftype, int32_t flags,
                       uint32_t mtu, const uint8_t* mac, uint8_t mac_len, bool has_ipv4,
                       uint32_t ip_be, uint32_t mask_be, bool has_brd) {
    if (idx_filter && idx_filter != index) return;
    const bool v2 = (op == 6);
    uint8_t* id = route_message::interface(out, v2, index, ifname, iftype, flags, mtu, mac, mac_len);
    if (index == 1 || index == 4) interface_stats(id, v2, index == 1);

    if (af == 0 || af == 2) {  // AF_UNSPEC or AF_INET
      // When a scoped Wireless CarPlay Wi-Fi link is active beside cellular, expose its
      // IPv4 address on en0 first so CoreUtils SocketGetInterfaceInfo matches sockets bound
      // to wlan0, while preserving the default route's address for cellular sockets.
      if (index == kEn0Index && link) {
        append_ipv4_addr(index, link.local, link.mask, link.mask != UINT32_MAX);
        // Keep mDNSResponder advertising only the CarPlay Wi-Fi address on en0 so
        // head units resolving _carplay-ctrl._tcp never receive a cellular IP.
        if (has_ipv4 && ip_be != link.local && !link.mdns_responder)
          append_ipv4_addr(index, ip_be, mask_be, has_brd);
      } else if (has_ipv4) {
        append_ipv4_addr(index, ip_be, mask_be, has_brd);
      }
    }
    // en0's IPv6 addresses are the host interface's: guest sockets use them as their
    // source, and callers look a socket's local address up here (CoreUtils'
    // SocketGetInterfaceInfo, for AirPlay). Link-local ones carry en0's scope, as
    // getsockname reports them.
    if (index == kEn0Index && (af == 0 || af == 30)) {
      // Android can withhold the netlink address list from app UIDs.
      // The effective source always comes first, including privacy addresses.
      if (native)
        route_message::ipv6(out, 0x0c, index, native.source.data(), native.mask().data());
      for (const auto& v6 : en0_v6) {
        if (native && !memcmp(v6.addr, native.source.data(), sizeof v6.addr)) continue;
        route_message::ipv6(out, 0x0c, index, v6.addr, v6.mask);
      }
    }
  };

  append_if(1, "lo0", 0x18 /* IFT_LOOP */, 0x8049, 16384, nullptr, 0, true,
            htonl(0x7f000001u), htonl(0xff000000u), false);
  append_if(4, "en0", 0x06 /* IFT_ETHER */, en0_flags(info), info.mtu, en0_mac, 6,
            info.addr != 0, info.addr, info.mask, info.mask != UINT32_MAX);

  return read_blob(out.data(), out.size(), oldp, oldlenp);
}

// NET_RT_DUMP (op == 1), NET_RT_DUMP2 (op == 7), and NET_RT_FLAGS[_PRIV] (op == 2, 10):
// Darwin arm64 routing table dump (XNU bsd/net/route.h rt_msghdr / rt_msghdr2, 92 bytes).
// Emits the active default route via en0 (index 4) when online so SCNetworkReachability and
// configd see a default path.
Sys net_rt_dump(int af, int op, int flags_arg, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return oldp ? Sys::fail(d::EFAULT_) : Sys::ok();
  const NetIfInfo info = net_if_info();
  std::vector<uint8_t> out;
  const int32_t flags = route_message::flags(info.gateway);
  const bool want_flags = (op != 2 && op != 10) || (flags & flags_arg) != 0;
  if (want_flags && info.addr && info.has_default && (af == 0 || af == 2)) {
    route_message::default_route(out, op == 7 ? 0x14 : 0x04 /* RTM_GET2 / RTM_GET */, info.gateway);
  }
  // native6 always has a verified default. A stacked or split IPv4
  // interface need not publish a full v4 default on the same link.
  if (info.native6 && (af == 0 || af == 30)) {
    const int32_t flags6 = route_message::flags(info.native6.gateway != IPv6Route::Address{});
    if ((op != 2 && op != 10) || (flags6 & flags_arg) != 0)
      route_message::default_route6(out, op == 7 ? 0x14 : 0x04, info.native6.gateway.data());
  }
  return read_blob(out.data(), out.size(), oldp, oldlenp);
}

// CTL_NET (4) / PF_LINK (18) / NETLINK_GENERIC (0): Darwin arm64 IFMIB
// (XNU bsd/net/if_mib.h struct ifmibdata with #pragma pack(4) struct if_data64, 180 bytes).
Sys net_if_mib(const int* name, unsigned n, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return oldp ? Sys::fail(d::EFAULT_) : Sys::ok();
  if (n < 5 || name[2] != 0) return Sys::fail(d::ENOENT_);
  // net.link.generic.system.ifcount (IFMIB_SYSTEM=1, IFMIB_IFCOUNT=1): highest if_index.
  if (n == 5 && name[3] == 1 && name[4] == 1) {
    int32_t ifcount = 4;
    return read_blob(&ifcount, sizeof ifcount, oldp, oldlenp);
  }
  const NetIfInfo info = net_if_info();
  auto append_mib = [&](std::vector<uint8_t>& dst, int idx) {
    // ifmibdata: 52B header + 128B pack(4) if_data64 = 180B.
    constexpr size_t kSize = 180;
    size_t base = dst.size();
    dst.resize(base + kSize, 0);
    uint8_t* p = dst.data() + base;
    const char* ifn = (idx == 1) ? "lo0" : "en0";
    memcpy(p, ifn, strlen(ifn));
    uint32_t flags = (idx == 1) ? 0x8049u : static_cast<uint32_t>(en0_flags(info));
    memcpy(p + 20, &flags, 4);
    uint8_t* d = p + 52;
    d[0] = (idx == 1) ? 0x18 : 0x06;  // ifi_type (IFT_LOOP / IFT_ETHER)
    d[3] = (idx == 1) ? 0 : 6;        // ifi_addrlen
    d[4] = (idx == 1) ? 0 : 14;       // ifi_hdrlen
    uint32_t mtu = (idx == 1) ? 16384u : info.mtu;
    memcpy(d + 8, &mtu, 4);
    if (idx == 1 || idx == 4) interface_stats(d, true, idx == 1);
  };
  if (n == 6 && name[3] == 2 && name[5] == 1) {  // IFMIB_IFDATA, idx, IFDATA_GENERAL
    if (name[4] != 1 && name[4] != 4) return Sys::fail(d::ENOENT_);
    std::vector<uint8_t> out;
    append_mib(out, name[4]);
    return read_blob(out.data(), out.size(), oldp, oldlenp);
  }
  if (n == 6 && name[3] == 3 && name[4] == 0 && name[5] == 1) {  // IFMIB_IFALLDATA, 0, IFDATA_GENERAL
    std::vector<uint8_t> out;
    append_mib(out, 1);
    append_mib(out, 4);
    return read_blob(out.data(), out.size(), oldp, oldlenp);
  }
  return Sys::fail(d::ENOENT_);
}

}  // namespace

uint32_t net_ipv4_source(uint32_t* mtu) {
  if (mtu) *mtu = 1500;
  return ipv4_source(htonl(0xc0000201), mtu);
}

// As for IPv4, ask the host which source it would choose. A connected
// datagram socket sends nothing. Use 2001:db8::1 (RFC 3849) so we never
// depend on reaching a particular vendor's service or a public resolver.
bool net_ipv6_source(uint8_t* addr, uint32_t* mtu) {
  int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return false;
  sockaddr_in6 dst{}, src{};
  dst.sin6_family = AF_INET6;
  dst.sin6_port = htons(443);
  dst.sin6_addr.s6_addr[0] = 0x20;
  dst.sin6_addr.s6_addr[1] = 0x01;
  dst.sin6_addr.s6_addr[2] = 0x0d;
  dst.sin6_addr.s6_addr[3] = 0xb8;
  dst.sin6_addr.s6_addr[15] = 1;
  socklen_t size = sizeof src;
  bool routed = !connect(fd, reinterpret_cast<sockaddr*>(&dst), sizeof dst) &&
                !getsockname(fd, reinterpret_cast<sockaddr*>(&src), &size);
  if (routed && mtu) {
    int value = 0;
    socklen_t n = sizeof value;
    *mtu = !getsockopt(fd, IPPROTO_IPV6, IPV6_MTU, &value, &n) && value >= 1280
               ? NetworkRoute::effective_mtu(value) : 1500u;
  }
  close(fd);
  const auto* a = &src.sin6_addr;
  if (!routed || src.sin6_family != AF_INET6 || IN6_IS_ADDR_UNSPECIFIED(a) ||
      IN6_IS_ADDR_LINKLOCAL(a) || IN6_IS_ADDR_LOOPBACK(a) ||
      IN6_IS_ADDR_MULTICAST(a) || IN6_IS_ADDR_V4MAPPED(a)) return false;
  if (addr) memcpy(addr, a, sizeof *a);
  return true;
}

Sys net_mib(const int* name, unsigned n, uint64_t oldp, uint64_t oldlenp) {
  if (n == 6 && name[1] == 17 && name[2] == 0) {  // PF_ROUTE
    int af = name[3], op = name[4], arg = name[5];
    if (op == 3 || op == 6) return net_rt_iflist(af, op, arg, oldp, oldlenp);
    if (op == 1 || op == 2 || op == 7 || op == 10) return net_rt_dump(af, op, arg, oldp, oldlenp);
  }
  if (n >= 5 && name[1] == 18) return net_if_mib(name, n, oldp, oldlenp);
  return Sys::fail(d::ENOENT_);
}

// configd listens for its own route acknowledgements. As the actual route belongs
// to Android, requests don't change it. Return an error if no reply could be queued.
Sys net_route_write(int fd, uint64_t buf, size_t len) {
  if (len < 92 || len > UINT16_MAX) return Sys::fail(d::EINVAL_);
  std::vector<uint8_t> packet(len);
  if (!copy_in(packet.data(), buf, len)) return Sys::fail(d::EFAULT_);
  uint16_t size;
  memcpy(&size, packet.data(), 2);
  if (size != len || packet[2] != 5) return Sys::fail(d::EINVAL_);
  packet[8] |= 0x40;  // RTF_DONE
  int32_t pid = proc::self_pid();
  memcpy(packet.data() + 16, &pid, 4);
  memset(packet.data() + 24, 0, 4);
  ssize_t n = send(fd, packet.data(), len, MSG_DONTWAIT | MSG_NOSIGNAL);
  return n < 0 ? Sys::fail(d::err(errno)) : Sys::ok(n);
}

// SIOCGIFCONF on Darwin arm64 uses 4-byte packing, including the user pointer.
Sys interface_list(uint64_t arg) {
  struct __attribute__((packed)) IfConf { int32_t size; uint64_t buf; } conf;
  static_assert(sizeof conf == 12);
  if (!copy_in(&conf, arg, sizeof conf)) return Sys::fail(d::EFAULT_);
  if (conf.size < 0) return Sys::fail(d::EINVAL_);
  NetIfInfo en = net_if_info();
  const auto link = wifi::carplay_link();
  uint8_t entries[3][32] = {};
  int count = 0;
  memcpy(entries[count], "lo0", 3);
  put_sin(entries[count] + 16, htonl(0x7f000001));
  count++;
  if (link) {
    memcpy(entries[count], "en0", 3);
    put_sin(entries[count] + 16, link.local);
    count++;
  }
  if (en.addr && en.addr != link.local && !link.mdns_responder) {
    memcpy(entries[count], "en0", 3);
    put_sin(entries[count] + 16, en.addr);
    count++;
  }
  int32_t len = count * 32;
  if (conf.buf) {
    len = std::min(len, conf.size / 32 * 32);
    if (len && !copy_out(conf.buf, entries, len)) return Sys::fail(d::EFAULT_);
  }
  return copy_out(arg, &len, sizeof len) ? Sys::ok() : Sys::fail(d::EFAULT_);
}

bool net_loopback(const sockaddr_storage& addr);
bool net_multipath(int fd);

// An AF_MULTIPATH socket's dual-stack host socket names an IPv4 peer in IPv6: as IPv4 again.
static void unmap_ipv4(sockaddr_storage& sa, socklen_t& len) {
  if (sa.ss_family != AF_INET6) return;
  sockaddr_in6 in6 = reinterpret_cast<const sockaddr_in6&>(sa);
  if (!IN6_IS_ADDR_V4MAPPED(&in6.sin6_addr)) return;
  sockaddr_in in{};
  in.sin_family = AF_INET;
  in.sin_port = in6.sin6_port;
  memcpy(&in.sin_addr, &in6.sin6_addr.s6_addr[12], 4);
  sa = {};
  memcpy(&sa, &in, sizeof in);
  len = sizeof in;
}

// SIOCGCONNINFO64 (XNU bsd/sys/socket_private.h, so_cinforeq64). Only
// describe established Internet peers. Linux exposes a pending error through
// SO_ERROR just once. Leave it to the guest, even on a failed async connect.
Sys connection_info(int fd, uint64_t arg) {
  struct Request {
    uint32_t cid, flags, index;
    int32_t error;
    uint64_t src;
    uint32_t src_len, pad;
    uint64_t dst;
    uint32_t dst_len, aux_type;
    uint64_t aux;
    uint32_t aux_len, pad2;
  } req;
  static_assert(sizeof req == 64);
  if (!copy_in(&req, arg, sizeof req)) return Sys::fail(d::EFAULT_);
  sockaddr_storage src{}, dst{};
  socklen_t slen = sizeof src, dlen = sizeof dst;
  if (getsockname(fd, reinterpret_cast<sockaddr*>(&src), &slen)) return Sys::fail(d::err(errno));
  if (src.ss_family != AF_INET && src.ss_family != AF_INET6) return Sys::fail(d::ENOTSUP_);
  if (getpeername(fd, reinterpret_cast<sockaddr*>(&dst), &dlen)) return Sys::fail(d::err(errno));
  pollfd pending{fd, 0, 0};
  if (poll(&pending, 1, 0) < 0) return Sys::fail(d::err(errno));
  if (pending.revents & POLLERR) return Sys::fail(d::ENOTSUP_);
  if (net_multipath(fd)) {
    unmap_ipv4(src, slen);
    unmap_ipv4(dst, dlen);
  }
  req.flags = 0x2 | 0x80;  // CIF_CONNECTED | CIF_PREFERRED
  req.index = net_loopback(dst) ? 1 : 4;
  req.error = 0;
  req.aux_type = req.aux_len = 0;
  auto address = [](sockaddr_storage& sa, socklen_t size, uint64_t ptr, uint32_t& len) {
    auto* bytes = reinterpret_cast<uint8_t*>(&sa);
    uint8_t family = sa.ss_family == AF_INET ? 2 : 30;
    bytes[0] = static_cast<uint8_t>(size);
    bytes[1] = family;
    if (ptr && len && !copy_out(ptr, bytes, std::min(size, len))) return false;
    len = size;
    return true;
  };
  if (!address(src, slen, req.src, req.src_len) || !address(dst, dlen, req.dst, req.dst_len) ||
      !copy_out(arg, &req, sizeof req)) return Sys::fail(d::EFAULT_);
  return Sys::ok();
}

bool net_en0_ipv4(uint32_t* addr, uint32_t* mask) {
  NetIfInfo info = net_if_info();
  if (addr) *addr = info.addr;
  if (mask) *mask = info.mask;
  return info.addr != 0;
}

bool net_ioctl(int fd, uint32_t cmd, uint64_t arg, Sys* out) {
  if (cmd == 0xc0407398u) {
    *out = connection_info(fd, arg);
    return true;
  }
  if ((cmd & 0xff00u) != ('i' << 8)) return false;
  int type;
  socklen_t size = sizeof type;
  if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &size)) {
    *out = Sys::fail(d::err(errno));
    return true;
  }
  if (cmd == 0xc00c6924u) {
    *out = interface_list(arg);
    return true;
  }
  // A single ifreq (or the same name prefix in the larger requests).
  char name[17] = {};
  if (!copy_in(name, arg, 16)) { *out = Sys::fail(d::EFAULT_); return true; }
  bool lo = !strcmp(name, "lo0");
  if (!lo && strcmp(name, "en0")) { *out = Sys::fail(d::ENXIO_); return true; }
  auto answer = [&](const auto& v) {
    *out = copy_out(arg + 16, &v, sizeof v) ? Sys::ok() : Sys::fail(d::EFAULT_);
    return true;
  };
  auto interface_mtu = [lo]() -> int32_t { return lo ? 16384 : static_cast<int32_t>(network_route().mtu); };
  switch (cmd) {
    case 0xc0206911u:  // SIOCGIFFLAGS
      return answer(static_cast<int16_t>(lo ? 0x8049 : en0_flags(net_if_info())));
    case 0xc0206922u: {  // SIOCGIFDSTADDR: Ethernet is not point-to-point
      if (!lo) { *out = Sys::fail(d::EADDRNOTAVAIL_); return true; }
      uint8_t sa[16];
      put_sin(sa, htonl(0x7f000001));
      return answer(sa);
    }
    case 0xc030694cu: {  // SIOCGIFINFO_IN6, in6_ondireq (bsd/netinet6/nd6.h)
      struct NdInfo {
        uint32_t link_mtu, max_mtu, base_reachable, reachable, retrans, flags;
        int32_t recalc;
        uint8_t hop_limit, received_ra, collisions, pad;
      };
      static_assert(sizeof(NdInfo) == 32);
      uint32_t link = std::max(1280, interface_mtu());  // IPv6 minimum, RFC 8200 section 5
      return answer(NdInfo{link, link, 30000, 30000, 1000, 1, 0, 64, 0, 0, 0});
    }
    // SIOCGIFAFLAG_IN6 (in6_ifreq): the addresses listed for en0 are the host's usable
    // ones, none tentative, duplicated or detached.
    case 0xc1206949u: return answer(int32_t{0});
    // The host already owns protocol attachment and autoconfiguration.
    // Acknowledge configd's setup requests only for these two interfaces.
    case 0xc0206950u:  // SIOCPROTOATTACH
    case 0xc0206926u:  // SIOCAUTOADDR
    case 0xc0206928u:  // SIOCARPIPLL
    case 0xc080696eu:  // SIOCPROTOATTACH_IN6_64
    case 0xc0806982u: {  // SIOCLL_START_64
      uint8_t request[128];
      *out = copy_in(request, arg, (cmd >> 16) & 0x1fff) ? Sys::ok() : Sys::fail(d::EFAULT_);
      return true;
    }
    case 0xc0206921u:  // SIOCGIFADDR
    case 0xc0206923u:  // SIOCGIFBRDADDR
    case 0xc0206925u: {  // SIOCGIFNETMASK
      NetIfInfo info = lo ? NetIfInfo{htonl(0x7f000001), htonl(0xff000000), 0} : net_if_info();
      if (auto link = wifi::carplay_link(); !lo && link) {
        info.addr = link.local;
        info.mask = link.mask;
      }
      if (!info.addr || (lo && cmd == 0xc0206923u)) {
        *out = Sys::fail(d::EADDRNOTAVAIL_);
        return true;
      }
      uint8_t sa[16];
      put_sin(sa, cmd == 0xc0206925u ? info.mask : cmd == 0xc0206923u ? info.addr | ~info.mask : info.addr);
      return answer(sa);
    }
    case 0xc0206933u: return answer(interface_mtu());  // SIOCGIFMTU
    case 0xc0206944u: {  // SIOCGIFDEVMTU
      int32_t devmtu[] = {interface_mtu(), 68, lo ? 16384 : 1500};
      return answer(devmtu);
    }
    case 0xc020695bu:  // SIOCGIFCAP
    case 0xc020698eu: return answer(uint64_t{0});  // SIOCGIFEFLAGS
    case 0xc020698au: return answer(lo || network_route().routed() || wifi::carplay_link() ? 100 : -2);  // SIOCGIFLINKQUALITYMETRIC
    case 0xc02069d9u: return answer(uint64_t{1});  // SIOCGIFGENERATIONID
    case 0xc02069a0u: return answer(uint32_t{!lo && !wifi::carplay_link() && network_route().expensive()});  // SIOCGIFEXPENSIVE
    case 0xc020699fu: {  // SIOCGIFTYPE: IFT, family, subfamily (WIFI=3 when Wi-Fi bridge enabled)
      uint32_t sub = (!lo && wifi::enabled()) ? 3u : 0u;
      uint32_t kind[] = {lo ? 24u : 6u, lo ? 1u : 2u, sub};
      return answer(kind);
    }
    // The functional classification is the one Network.framework already gets
    // from NECP COPY_INTERFACE. It is independent of the Ethernet medium.
    case 0xc02069adu: {  // SIOCGIFFUNCTIONALTYPE
      if (lo) return answer(1u);
      if (wifi::carplay_link()) return answer(3u);  // IFRTYPE_FUNCTIONAL_WIFI_INFRA
      return answer(network_route().functional_type());
    }
    case 0xc02c6938u:  // SIOCGIFMEDIA
    case 0xc02c6948u: {  // SIOCGIFXMEDIA
      if (lo) { *out = Sys::fail(d::ENXIO_); return true; }
      int32_t count;
      uint64_t list;
      if (!copy_in(&count, arg + 32, 4) || !copy_in(&list, arg + 36, 8)) {
        *out = Sys::fail(d::EFAULT_);
        return true;
      }
      const auto route = network_route();
      const auto link = wifi::carplay_link();
      const int32_t media = (link || wifi::control_plane()) ? 0x80 : route.media(wifi::enabled());
      if (count > 0 && list && !copy_out(list, &media, sizeof media)) {
        *out = Sys::fail(d::EFAULT_);
        return true;
      }
      bool up = link || route.addr != 0 || (wifi::enabled() && wifi::associated());
      int32_t result[] = {media, 0, up ? 3 : 1, up ? media : 0, 1};
      return answer(result);
    }
    default: return false;
  }
}
}  // namespace idroid::trap
