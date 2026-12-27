// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <errno.h>
#include <poll.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

// Darwin libproc entry points used by the IPA update check. The iOS
// SDK does not declare these in the installer's public headers.
extern int proc_listpids(uint32_t type, uint32_t typeinfo, void *buffer, int buffersize);
extern int proc_pidpath(int pid, void *buffer, uint32_t buffersize);

// The installer runs as guest root. PROC_ALL_PIDS and proc_pidpath read the
// guest's process table (kernel/bsd_proc.cpp), never Android's /proc.
static inline const char *ipaContainerPath(const char *path) {
  return !strncmp(path, "/private/var/", 13) ? path + 8 : path;
}

enum IpaActivity { IPA_IDLE, IPA_RUNNING, IPA_UNKNOWN_ACTIVITY };

static inline enum IpaActivity ipaActivity(const char *container) {
  const char *dir = ipaContainerPath(container);
  size_t len = strlen(dir);
  while (len && dir[len - 1] == '/') --len;
  if (!len) return IPA_UNKNOWN_ACTIVITY;

  int32_t pids[512]; // kernel/proc.h kMaxProcs
  int got = proc_listpids(1 /* PROC_ALL_PIDS */, 0, pids, sizeof pids);
  // An empty or failed snapshot cannot establish that the app exited.
  if (got <= 0 || got > (int)sizeof pids || got % sizeof(*pids)) return IPA_UNKNOWN_ACTIVITY;
  for (int i = 0; i < got / (int)sizeof(*pids); ++i) {
    char path[4096];
    if (pids[i] <= 1) continue;
    // The syscall returns zero after copying the path. Accept either a
    // populated buffer or the libproc wrapper's positive length convention.
    path[0] = 0;
    if (proc_pidpath(pids[i], path, sizeof path) < 0 || !path[0]) continue;
    path[sizeof path - 1] = 0;
    const char *exe = ipaContainerPath(path);
    if (!strncmp(dir, exe, len) && exe[len] == '/') {
      // Compare the container, not a possibly changed bundle or executable
      // name. Do not wait indefinitely for a system-hosted widget extension.
      const char *app = strstr(exe + len, ".app/");
      if (app && !strstr(app, ".appex/")) return IPA_RUNNING;
    }
  }
  return IPA_IDLE;
}

// A poll error or hangup does not mean a blocking FIFO read can proceed.
// Return 1 for readable data, 0 to check for exits, -1 to reopen the FIFO.
static inline int ipaPollInbox(int fd, int timeout) {
  struct pollfd wakeup = {.fd = fd, .events = POLLIN};
  int ready;
  do {
    ready = poll(&wakeup, 1, timeout);
  } while (ready < 0 && errno == EINTR);
  if (ready <= 0) return ready;
  return (wakeup.revents & POLLIN) ? 1 : -1;
}
