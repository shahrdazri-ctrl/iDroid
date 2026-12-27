// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// Public mach-o/{fat,loader}.h layouts on little-endian iOS. As in
// fwprep's completeAgent and AppCryptex.present, check the system helper
// for incomplete extraction without loading any code or reading identities.
static bool agentRead(int fd, void *out, size_t bytes, off_t offset) {
  size_t done = 0;
  while (done < bytes) {
    ssize_t n = pread(fd, (uint8_t *)out + done, bytes - done, offset + done);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    done += n;
  }
  return true;
}

static bool agentSegmentsPresent(const uint8_t *cmd, uint32_t count, uint32_t bytes, uint64_t size) {
  bool covered = false;
  uint32_t left = bytes;
  for (uint32_t i = 0; i < count; ++i) {
    if (left < 8) return false;
    uint32_t kind, width;
    memcpy(&kind, cmd, 4);
    memcpy(&width, cmd + 4, 4);
    if (width < 8 || width > left) return false;
    if (kind == 0x19) { // LC_SEGMENT_64
      if (width < 72) return false;
      uint64_t off, length;
      memcpy(&off, cmd + 40, 8);
      memcpy(&length, cmd + 48, 8);
      if (length && (off > size || length > size - off)) return false;
      if (!off && length >= 32 + bytes) covered = true;
    }
    cmd += width;
    left -= width;
  }
  return covered && !left;
}

static bool agentImagePresent(int fd, int64_t fileSize) {
  uint32_t h[8];
  if (fileSize < 104 || !agentRead(fd, h, sizeof h, 0)) return false;
  uint64_t start = 0, size = fileSize;
  if (h[0] == 0xbebafeca || h[0] == 0xbfbafeca) {
    uint32_t count = __builtin_bswap32(h[1]), width = h[0] == 0xbebafeca ? 20 : 32;
    if (!count || count > 256 || count > (size - 8) / width) return false;
    for (uint32_t i = 0; i < count; ++i) {
      if (!agentRead(fd, h, width, 8 + i * width)) return false;
      if (__builtin_bswap32(h[0]) != 0x0100000c) continue;
      uint64_t off = __builtin_bswap32(h[2]), length = __builtin_bswap32(h[3]);
      if (width == 32) {
        off = (off << 32) | length;
        length = ((uint64_t)__builtin_bswap32(h[4]) << 32) | __builtin_bswap32(h[5]);
      }
      if (off > size || length > size - off) continue;
      start = off;
      size = length;
      break;
    }
    if (start < 8 + count * width || size < 104 || !agentRead(fd, h, sizeof h, start)) return false;
  }
  uint32_t count = h[4], bytes = h[5];
  if (h[0] != 0xfeedfacf || h[1] != 0x0100000c || h[3] != 2 || !count ||
      count > bytes / 8 || bytes > (1u << 20) || bytes > size - 32) return false;
  uint8_t *commands = malloc(bytes);
  bool ok = commands && agentRead(fd, commands, bytes, start + 32) &&
            agentSegmentsPresent(commands, count, bytes, size);
  free(commands);
  return ok;
}
