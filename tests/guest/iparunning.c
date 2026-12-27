// SPDX-License-Identifier: GPL-3.0-or-later
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>

// Include before the fakes so this test also checks the installer's
// declarations on an SDK without libproc.h.
#define proc_listpids list
#define proc_pidpath stubPath
#include "../../guest/installer/ipa_running.h"
#undef proc_listpids
#undef proc_pidpath

static const char *running;
static int unavailable, zeroResult;
int list(uint32_t type, uint32_t arg, void *buffer, int size) {
  assert(type == 1 && !arg);
  if (unavailable) return unavailable - 1;
  assert(size >= 12);
  int32_t *pids = buffer;
  pids[0] = 1;
  pids[1] = 99;
  pids[2] = 100;
  return 12;
}

int stubPath(int pid, void *buffer, uint32_t size) {
  assert(pid != 1);
  if (pid == 99 || !running) return 0; // exited since the snapshot
  int n = snprintf(buffer, size, "%s", running);
  return zeroResult ? 0 : n;
}

int main(void) {
  const char *container = "/var/containers/Bundle/Application/ABC/";
  running = "/private/var/containers/Bundle/Application/ABC/Old.app/Runner";
  assert(ipaActivity(container) == IPA_RUNNING);
  zeroResult = 1;
  assert(ipaActivity(container) == IPA_RUNNING);
  zeroResult = 0;
  running = "/var/containers/Bundle/Application/ABC/Reader.app/Reader";
  assert(ipaActivity("/private/var/containers/Bundle/Application/ABC") == IPA_RUNNING);
  running = "/var/containers/Bundle/Application/ABCD/Reader.app/Reader";
  assert(ipaActivity(container) == IPA_IDLE);
  running = "/var/containers/Bundle/Application/ABC/Old.app/PlugIns/Widget.appex/Widget";
  assert(ipaActivity(container) == IPA_IDLE);
  running = NULL;
  assert(ipaActivity(container) == IPA_IDLE);
  unavailable = 1;
  assert(ipaActivity(container) == IPA_UNKNOWN_ACTIVITY);
  unavailable = 4; // partial PID
  assert(ipaActivity(container) == IPA_UNKNOWN_ACTIVITY);
  unavailable = 0;
  assert(ipaActivity(container) == IPA_IDLE);

  int fds[2];
  assert(pipe(fds) == 0);
  assert(ipaPollInbox(fds[0], 0) == 0);
  assert(write(fds[1], "U", 1) == 1);
  assert(ipaPollInbox(fds[0], 100) == 1);
  char command;
  assert(read(fds[0], &command, 1) == 1 && command == 'U');
  close(fds[1]);
  assert(ipaPollInbox(fds[0], 100) == -1);
  close(fds[0]);
  assert(ipaPollInbox(fds[0], 100) == -1);
  puts("done");
}
