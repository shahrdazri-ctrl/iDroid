// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Only for --log services --only ... on a disposable boot. Compare the
// guest's own port 443 peers with recent resolver answers. No additional
// queries, packet data or certificate handling. A shared IP, connection
// reuse or a proxy makes this a hint, never authentication of a server.
#include <arpa/inet.h>
#include <cerrno>
#include <cstring>
#include <ctime>
#include <iterator>

#include "host_resolution.h"
#include "service_domains.h"
#include "shm.h"

namespace idroid::service_peers {

inline in6_addr mapped(const void* v4) {
  in6_addr a{};
  a.s6_addr[10] = a.s6_addr[11] = 0xff;
  memcpy(a.s6_addr + 12, v4, 4);
  return a;
}

// An anonymous per-boot ring. Each sample matches only the last minute
// of answers. Different service groups on the same address are ambiguous.
struct Table {
  struct Answer {
    in6_addr address;
    time_t expires;
    char group;
  };
  shm::Lock lock;
  Answer entries[512];
  unsigned next;

  void note(const in6_addr& address, char group, time_t now) {
    entries[next] = {address, now + 60, group};
    next = (next + 1) % std::size(entries);
  }

  char match(const in6_addr& address, time_t now) const {
    char result = '?';
    for (const auto& entry : entries) {
      if (entry.expires <= now || !IN6_ARE_ADDR_EQUAL(&entry.address, &address)) continue;
      if (result != '?' && entry.group != result) return '*';
      result = entry.group;
    }
    return result;
  }
};

inline Table* table;

inline void resolved(const char* name, const uint8_t* v4, size_t bytes, const IdroidDnsAddresses& both) {
  int saved = errno;
  timespec now{};
  if (clock_gettime(CLOCK_MONOTONIC, &now) == 0) {
    const char group = idroidDnsGroup(name);
    shm::Hold h(table->lock);
    for (size_t i = 0; i + 4 <= bytes; i += 4) table->note(mapped(v4 + i), group, now.tv_sec);
    for (uint32_t i = 0; i < both.n6 && i < std::size(both.v6); ++i) {
      in6_addr address{};
      memcpy(&address, both.v6[i], sizeof address);
      table->note(address, group, now.tv_sec);
    }
  }
  errno = saved;
}

inline char peer(int fd) {
  sockaddr_storage peer{};
  socklen_t length = sizeof peer;
  if (!table || getpeername(fd, reinterpret_cast<sockaddr*>(&peer), &length)) return '?';
  in6_addr address{};
  if (peer.ss_family == AF_INET && length >= sizeof(sockaddr_in)) {
    auto& v4 = reinterpret_cast<const sockaddr_in&>(peer);
    if (v4.sin_port != htons(443)) return '?';
    address = mapped(&v4.sin_addr);
  } else if (peer.ss_family == AF_INET6 && length >= sizeof(sockaddr_in6)) {
    auto& v6 = reinterpret_cast<const sockaddr_in6&>(peer);
    if (v6.sin6_port != htons(443)) return '?';
    address = v6.sin6_addr;
  } else return '?';
  timespec now{};
  if (clock_gettime(CLOCK_MONOTONIC, &now)) return '?';
  shm::Hold h(table->lock);
  return table->match(address, now.tv_sec);
}

}  // namespace idroid::service_peers
