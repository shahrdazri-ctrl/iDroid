// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>

namespace idroid::mig {
// Advisory room for an iOS app to grow. Keep one tenth of physical RAM
// (at most 1 GiB) for Android, other apps and GPU allocations. Under pressure
// never reserve more than half of the remaining pool. Existing RSS limits
// still apply. This is a hint to callers, never an allocation or kill policy.
constexpr uint64_t app_headroom(uint64_t total, uint64_t available) {
  constexpr uint64_t gib = 1ull << 30;
  uint64_t reserve = total / 10 < gib ? total / 10 : gib;
  if (reserve > available / 2) reserve = available / 2;
  return available - reserve;
}
}  // namespace idroid::mig
