// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <sys/types.h>

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace idroid::hostlink {

// Forward a speaker cycle straight from its receive buffer when the
// stream is writable. Only copy bytes the socket did not accept. Audio
// records can be dropped for lag before push(), never after a prefix
// has been sent. A fatal write error belongs to this client alone.
class SpeakerOutput {
 public:
  size_t size() const { return bytes_.size() - start_; }
  bool empty() const { return start_ == bytes_.size(); }
  void clear() {
    bytes_.clear();
    start_ = 0;
  }

  template <class Send>
  bool push(const void* buffer, size_t count, Send send) {
    const auto* data = static_cast<const uint8_t*>(buffer);
    size_t pos = 0;
    if (empty() && !forward(data, count, pos, send)) return false;
    if (pos == count) return true;
    // Bound storage even for a client making a little progress on
    // every write. A partially sent record stays ahead of new records.
    if (start_ && count - pos > bytes_.capacity() - bytes_.size()) {
      bytes_.erase(bytes_.begin(), bytes_.begin() + start_);
      start_ = 0;
    }
    bytes_.insert(bytes_.end(), data + pos, data + count);
    return true;
  }

  template <class Send>
  bool flush(Send send) {
    if (!forward(bytes_.data(), bytes_.size(), start_, send)) return false;
    if (empty()) clear();
    return true;
  }

 private:
  template <class Send>
  static bool forward(const uint8_t* data, size_t length, size_t& pos, Send send) {
    while (pos < length) {
      ssize_t written = send(data + pos, length - pos);
      if (written > 0) pos += static_cast<size_t>(written);
      else if (written < 0 && errno == EINTR) continue;
      else return written < 0 && (errno == EAGAIN || errno == EWOULDBLOCK);
    }
    return true;
  }

  std::vector<uint8_t> bytes_;
  size_t start_ = 0;
};

}  // namespace idroid::hostlink
