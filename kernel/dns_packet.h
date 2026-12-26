// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// RFC 1035 and RFC 3596. Single IN A or AAAA query for hosts without
// dnsproxyd. No EDNS, recursion in the parser or cache of resolver replies.
#include <algorithm>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <poll.h>
#include <span>
#include <string_view>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

namespace idroid::dns {
using Packet = std::span<const uint8_t>;

inline uint16_t word(Packet p, size_t at) { return (uint16_t(p[at]) << 8) | p[at + 1]; }

// Uncompressed wire names, including label lengths and the root. Pointers
// can only refer to a prior part of the packet. Keep each expansion bounded.
struct Name {
  uint8_t data[255];
  size_t size = 0;

  bool read(Packet p, size_t& offset) {
    size = 0;
    size_t pos = offset, end = p.size();
    while (pos < end) {
      uint8_t n = p[pos++];
      if ((n & 0xc0) == 0xc0) {
        if (pos == end) return false;
        size_t ref = ((n & 0x3f) << 8) | p[pos++];
        if (ref < 12 || ref >= pos - 2) return false;
        if (end == p.size()) offset = pos;
        end = pos - 2;
        pos = ref;
        continue;
      }
      if (n > 63 || pos + n > end || size + n + 1 > sizeof data) return false;
      data[size++] = n;
      if (!n) {
        if (end == p.size()) offset = pos;
        return true;
      }
      for (size_t i = 0; i < n; ++i) {
        uint8_t c = p[pos++];
        data[size++] = c >= 'A' && c <= 'Z' ? c + ('a' - 'A') : c;
      }
    }
    return false;
  }

  bool operator==(const Name& other) const {
    return size == other.size && !memcmp(data, other.data, size);
  }
};

struct Question {
  static constexpr uint8_t kA = 1, kAAAA = 28;
  uint8_t bytes[12 + 255 + 4]{};
  size_t size = 0;

  bool build(std::string_view name, uint16_t id, uint8_t type) {
    size = 0;
    if (!name.empty() && name.back() == '.') name.remove_suffix(1);
    if (name.empty() || name.size() > 253 || name.back() == '.' || (type != kA && type != kAAAA)) return false;
    bytes[0] = id >> 8;
    bytes[1] = id;
    bytes[2] = 1;  // RD
    bytes[5] = 1;  // QDCOUNT
    size_t at = 12;
    while (!name.empty()) {
      size_t dot = name.find('.');
      auto label = name.substr(0, dot);
      if (label.empty() || label.size() > 63) return false;
      bytes[at++] = static_cast<uint8_t>(label.size());
      memcpy(bytes + at, label.data(), label.size());
      at += label.size();
      if (dot == name.npos) break;
      name.remove_prefix(dot + 1);
    }
    bytes[at++] = 0;
    bytes[at++] = 0;
    bytes[at++] = type;
    bytes[at++] = 0;
    bytes[at++] = 1;  // IN
    size = at;
    return true;
  }

  // Return true for an answer from the selected server, including NODATA
  // and NXDOMAIN. Neither is a reason to query a different network.
  bool answer(Packet p, std::span<uint8_t> out, size_t& length) const {
    if (!size || p.size() < 12 || p.size() > 512 || memcmp(p.data(), bytes, 2) ||
        (p[2] & 0xfa) != 0x80 || word(p, 4) != 1) return false;
    uint8_t rcode = p[3] & 15, type = bytes[size - 3];
    if (rcode != 0 && rcode != 3) return false;
    size_t q = 12, at = 12;
    Name wanted, owner;
    if (!wanted.read({bytes, size}, q) || !owner.read(p, at) || !(owner == wanted) ||
        at + 4 > p.size() || memcmp(&p[at], bytes + q, 4)) return false;
    at += 4;
    uint8_t staged[256];
    size_t used = 0;
    for (uint16_t left = word(p, 6); left && !rcode; --left) {
      if (!owner.read(p, at) || at + 10 > p.size()) return false;
      uint16_t kind = word(p, at), cls = word(p, at + 2), len = word(p, at + 8);
      at += 10;
      if (at + len > p.size()) return false;
      if (cls == 1 && owner == wanted) {
        if (kind == 5) {  // Follow CNAMEs in the answer section.
          size_t next = at;
          if (!wanted.read(p, next) || next != at + len) return false;
        } else if (kind == type && len == (type == kA ? 4 : 16) &&
                   used + len <= out.size() && used + len <= sizeof staged) {
          memcpy(staged + used, p.data() + at, len);
          used += len;
        }
      }
      at += len;
    }
    if (used) memcpy(out.data(), staged, used);
    length = used;
    return true;
  }
};

inline int64_t now_ms() {
  timespec t{};
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

// Send A and AAAA on separate connected UDP sockets. A server answering
// one family slowly must not double the lookup timeout. Answers can come
// back in either order. Never repeat a completed family at another server.
struct Lookup {
  Question question[2];
  std::span<uint8_t> buffers[2];
  size_t lengths[2]{};
  bool done[2]{};

  bool prepare(std::string_view name, const uint16_t (&ids)[2]) {
    lengths[0] = lengths[1] = 0;
    done[0] = false;
    done[1] = buffers[1].empty();
    return question[0].build(name, ids[0], Question::kA) &&
           (done[1] || question[1].build(name, ids[1], Question::kAAAA));
  }

  bool complete() const { return done[0] && done[1]; }

  void query(const sockaddr* server, socklen_t size, int64_t deadline, bool ipv4_usable) {
    pollfd fds[2] = {{-1, POLLIN, 0}, {-1, POLLIN, 0}};
    int pending = 0;
    for (int i = 0; i != 2; ++i) {
      if (done[i]) continue;
      int fd = socket(server->sa_family, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
      if (fd < 0) continue;
      const auto& q = question[i];
      if (connect(fd, server, size) ||
          send(fd, q.bytes, q.size, MSG_NOSIGNAL) != static_cast<ssize_t>(q.size)) {
        close(fd);
        continue;
      }
      fds[i].fd = fd;
      ++pending;
    }
    while (pending) {
      int64_t remaining = deadline - now_ms();
      if (remaining <= 0) break;
      int n = poll(fds, 2, static_cast<int>(remaining));
      if (n < 0 && errno == EINTR) continue;
      if (n <= 0) break;
      for (int i = 0; i != 2; ++i) {
        auto& p = fds[i];
        if (p.fd < 0 || !p.revents) continue;
        uint8_t reply[513];  // an oversize packet must never look complete
        ssize_t count = recv(p.fd, reply, sizeof reply, 0);
        if (count > 0) {
          done[i] = question[i].answer({reply, static_cast<size_t>(count)}, buffers[i], lengths[i]);
          if (!done[i] && !(p.revents & (POLLERR | POLLHUP | POLLNVAL))) continue;
          // Keep a silent second family from blocking a usable answer
          // for seconds. On native IPv6, still wait for DNS64 after A.
          if (lengths[i] && (i == 1 || ipv4_usable)) deadline = std::min(deadline, now_ms() + 250);
        }
        close(p.fd);
        p.fd = -1;
        --pending;
      }
    }
    for (const auto& p : fds) if (p.fd >= 0) close(p.fd);
  }
};
}  // namespace idroid::dns
