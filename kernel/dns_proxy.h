// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <arpa/inet.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <iterator>
#include <sys/socket.h>

#include "host_resolution.h"

namespace idroid::trap {
// Parse a connected Android dnsproxyd stream after sending a getaddrinfo query.
// Presence, flags, family, type, protocol, address length, and canon_len are big-endian;
// the sockaddr payload itself is native. Always drain the canonical name
// and each record, even if one address family has filled its buffer.
static_assert(sizeof(IdroidDnsAddresses) == 328);
inline bool query_dnsproxyd_stream(int fd, const char* name, size_t name_len, uint8_t* stage,
                                   size_t stage_cap, size_t* out_len, IdroidDnsAddresses* both = nullptr) {
  char query[320];
  int n = snprintf(query, sizeof query, "getaddrinfo %.*s ^ 0 %d 1 6 0", static_cast<int>(name_len), name,
                   both ? AF_UNSPEC : AF_INET) + 1;
  if (n <= 0 || static_cast<size_t>(n) > sizeof query) return false;
  for (int sent = 0; sent < n;) {
    ssize_t count = send(fd, query + sent, n - sent, MSG_NOSIGNAL);
    if (count < 0 && errno == EINTR) continue;
    if (count <= 0) return false;
    sent += static_cast<int>(count);
  }
  // One request per connection. Consume as much of a queued answer as
  // possible in each recv instead of trapping once per scalar field.
  // A null destination skips padding or a canonical name in place.
  uint8_t buffer[1024];
  size_t begin = 0, end = 0;
  auto recv_exact = [&](void* dst, size_t want) {
    auto* p = static_cast<uint8_t*>(dst);
    while (want) {
      if (begin == end) {
        ssize_t count = recv(fd, buffer, sizeof buffer, 0);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return false;
        begin = 0;
        end = static_cast<size_t>(count);
      }
      size_t chunk = std::min(want, end - begin);
      if (p) {
        memcpy(p, buffer + begin, chunk);
        p += chunk;
      }
      begin += chunk;
      want -= chunk;
    }
    return true;
  };
  char status[4];
  if (!recv_exact(status, 4) || memcmp(status, "222", 4) != 0) return false;
  uint32_t present = 0;
  while (recv_exact(&present, sizeof present) && present) {
    uint32_t header[5] = {};
    if (!recv_exact(header, sizeof header)) break;
    uint32_t addr_len = ntohl(header[4]);
    if (addr_len > 1024) break;
    sockaddr_storage sa{};
    size_t copy_n = std::min<size_t>(addr_len, sizeof sa);
    if (copy_n && !recv_exact(&sa, copy_n)) break;
    if (!recv_exact(nullptr, addr_len - copy_n)) break;
    uint32_t canon_be = 0;
    if (!recv_exact(&canon_be, sizeof canon_be)) break;
    uint32_t canon_len = ntohl(canon_be);
    if (canon_len > 1024 || !recv_exact(nullptr, canon_len)) break;
    if (ntohl(header[1]) != sa.ss_family) continue;
    if (addr_len >= sizeof(sockaddr_in) && sa.ss_family == AF_INET && *out_len + 4 <= stage_cap) {
      memcpy(stage + *out_len, &reinterpret_cast<const sockaddr_in*>(&sa)->sin_addr, 4);
      *out_len += 4;
    } else if (both && addr_len >= sizeof(sockaddr_in6) && sa.ss_family == AF_INET6 &&
               both->n6 < std::size(both->v6)) {
      const auto* v6 = reinterpret_cast<const sockaddr_in6*>(&sa);
      // A plain AAAA answer has no place to carry an interface scope.
      if (v6->sin6_scope_id || IN6_IS_ADDR_LINKLOCAL(&v6->sin6_addr) ||
          IN6_IS_ADDR_V4MAPPED(&v6->sin6_addr)) continue;
      memcpy(both->v6[both->n6++], &v6->sin6_addr, 16);
    }
  }
  return true;
}

}  // namespace idroid::trap
