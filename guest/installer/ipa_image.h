// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

// Mach-O fields and constants from the SDK's mach/machine.h and mach-o/{loader,fat}.h.
// Byte reads also work for universal images with unaligned slice offsets.
enum IpaIssue { IPA_OK, IPA_SHORT, IPA_ARCH, IPA_TYPE, IPA_ENCRYPTED, IPA_PLATFORM, IPA_NEWER, IPA_LIBRARY, IPA_LIMIT };
typedef bool (*IpaDependency)(void *context, const char *name, bool runPath);
enum IpaKind { IPA_EXECUTABLE = 2, IPA_DYLIB = 6 }; // MH_EXECUTE, MH_DYLIB

static inline uint32_t ipaWord(const uint8_t *p) {
  return p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

static inline enum IpaIssue ipaSlice(const uint8_t *p, size_t size, uint32_t os, enum IpaKind kind,
                                    IpaDependency dependency, void *context) {
  if (size < 32) return IPA_SHORT;
  if (ipaWord(p) != 0xfeedfacf || ipaWord(p + 4) != 0x100000c) return IPA_ARCH;
  if (ipaWord(p + 12) != (uint32_t)kind) return IPA_TYPE;
  uint32_t count = ipaWord(p + 16), bytes = ipaWord(p + 20);
  if (bytes > size - 32 || count > bytes / 8) return IPA_SHORT;
  p += 32;
  bool platform = false, ios = false;
  uint32_t minimum = 0;
  for (uint32_t i = 0; i < count; ++i) {
    if (bytes < 8) return IPA_SHORT;
    uint32_t cmd = ipaWord(p), length = ipaWord(p + 4);
    if (length < 8 || length > bytes) return IPA_SHORT;
    if (cmd == 0x21 || cmd == 0x2c) { // LC_ENCRYPTION_INFO[_64]
      if (length < (cmd == 0x21 ? 20u : 24u)) return IPA_SHORT;
      if (ipaWord(p + 16)) return IPA_ENCRYPTED;
    } else if (cmd == 0x32) { // LC_BUILD_VERSION, potentially more than one platform
      if (length < 24) return IPA_SHORT;
      platform = true;
      if (ipaWord(p + 8) == 2) {
        ios = true;
        minimum = ipaWord(p + 12);
      }
    } else if (cmd == 0x25 || cmd == 0x24 || cmd == 0x2f || cmd == 0x30) {
      if (length < 16) return IPA_SHORT;
      platform = true;
      if (cmd == 0x25) { // LC_VERSION_MIN_IPHONEOS
        ios = true;
        minimum = ipaWord(p + 8);
      }
    } else if (cmd == 0xc || cmd == 0x8000001f || cmd == 0x80000023 || cmd == 0x8000001c) {
      // Required load, re-export or upward dependency. Weak imports are optional.
      bool runPath = cmd == 0x8000001c; // LC_RPATH
      uint32_t header = runPath ? 12 : 24;
      if (length < header) return IPA_SHORT;
      uint32_t offset = ipaWord(p + 8);
      if (offset < header || offset >= length || !p[offset] ||
          !memchr(p + offset, 0, length - offset > 4096 ? 4096 : length - offset)) return IPA_SHORT;
      if (dependency && !dependency(context, (const char *)p + offset, runPath)) return IPA_LIBRARY;
    }
    p += length;
    bytes -= length;
  }
  if (platform && !ios) return IPA_PLATFORM;
  return os && minimum > os ? IPA_NEWER : IPA_OK;
}

static inline enum IpaIssue ipaImage(const uint8_t *p, size_t size, uint32_t os, enum IpaKind kind,
                                    IpaDependency dependency, void *context) {
  if (size < 8) return IPA_SHORT;
  if (ipaWord(p) != 0xbebafeca) return ipaSlice(p, size, os, kind, dependency, context);
  uint32_t count = __builtin_bswap32(ipaWord(p + 4));
  if (count > 4096 || count > (size - 8) / 20) return IPA_SHORT;
  bool found = false;
  for (uint32_t i = 0; i < count; ++i) {
    const uint8_t *arch = p + 8 + 20 * i;
    if (__builtin_bswap32(ipaWord(arch)) != 0x100000c) continue;
    uint32_t start = __builtin_bswap32(ipaWord(arch + 8));
    uint32_t length = __builtin_bswap32(ipaWord(arch + 12));
    if (start < 8 + 20 * count || start > size || length > size - start) return IPA_SHORT;
    // Match the CLI rejection of overlapping ARM64 ranges. The table may
    // list slices in a different order from their data in the file.
    for (uint32_t j = 0; j < i; ++j) {
      const uint8_t *previous = p + 8 + 20 * j;
      if (__builtin_bswap32(ipaWord(previous)) != 0x100000c) continue;
      size_t at = __builtin_bswap32(ipaWord(previous + 8));
      size_t bytes = __builtin_bswap32(ipaWord(previous + 12));
      if (start < at + bytes && at < (size_t)start + length) return IPA_SHORT;
    }
    // The iOS loader uses the first ARM64 slice. Check structural integrity and
    // encryption on every ARM64 slice, even those that won't execute.
    enum IpaIssue issue = ipaSlice(p + start, length, found ? 0 : os, kind, found ? NULL : dependency, context);
    if (issue != IPA_OK && !(found && issue == IPA_PLATFORM)) return issue;
    found = true;
  }
  return found ? IPA_OK : IPA_ARCH;
}
