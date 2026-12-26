// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// A Darwin 26 SDK cannot link against the iOS 27 pipe2 and dup3 declarations.
// Resolve the real libsystem entry points on the guest in that build. Missing
// functions fail the tests, with no emulation via pipe, dup2 or fcntl.
#include <fcntl.h>
#include <unistd.h>
#ifndef O_CLOFORK
#include <dlfcn.h>
#include <errno.h>

#define O_CLOFORK 0x08000000  // Darwin 27, see kernel/darwin.h

static inline int guest_pipe2(int fds[2], int flags) {
  int (*call)(int*, int) = (int (*)(int*, int))dlsym(RTLD_DEFAULT, "pipe2");
  if (call) return call(fds, flags);
  errno = ENOSYS;
  return -1;
}

static inline int guest_dup3(int from, int to, int flags) {
  int (*call)(int, int, int) = (int (*)(int, int, int))dlsym(RTLD_DEFAULT, "dup3");
  if (call) return call(from, to, flags);
  errno = ENOSYS;
  return -1;
}

#define pipe2 guest_pipe2
#define dup3 guest_dup3
#endif
