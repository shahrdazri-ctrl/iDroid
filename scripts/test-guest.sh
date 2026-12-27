#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Runs the guest tests that check themselves (each prints "done" when everything held) on
# the device, one ikernel per test, and the host-side tests. Needs scripts/build.sh and
# scripts/build-guest.sh to have run. Stops a system booted with scripts/boot.sh; with
# IDROID_TARGET=app the tests run on the app's firmware beside the app's system, which goes
# on (scripts/run.sh); with IDROID_TARGET=local they run on this machine (arm64 Linux), no
# device and no adb.
#   scripts/test-guest.sh [--no-host] [test...]
#   scripts/test-guest.sh hidkeyboard hidmouse hidgamepad   # isolated panels; leave a booted system running
cd "$(dirname "$0")/.." || exit 1
HOST=1
if [ "${1:-}" = --no-host ]; then HOST=0; shift; fi
TESTS="${*:-foundation swiftapp installtxn ipaimage iparunning spawn fork appfork xpcreply xpcburst manyports portsets surfacetiles bigdir volattr vfsconf pwritev openlock punchrace preallocate setattrlist clone mementry mainpanel panelpower workloops workloop_sync bootfixes vmreclaim fileport killed terminate killperm dirtytrack exitquiet mincore persona auditsession settid issetugid isa portchurn devid deviceid workgroup remapshare vmcopy sendonce machnotify rwlock condtarget decoderthreads threadprobe semshare surfaceport network necpclaim kqclear kqproc kqexec fsevents kqwatch kqkill hidmotion motionattitude hidkeyboard hidmouse hidgamepad timebase itimer aio torch quickactions csreplace once location remove shebang miscfault machfault syncfile procfault bsdfault latemap sysctlfault fsfault threadfault kqfault sendfile sigstackfault sigfault}"
# Android SELinux can deny the shell user pathname Unix sockets. The app and
# local targets run this by default. A shell with permission can request it explicitly.
if [ -z "$*" ] && [ "${IDROID_TARGET:-shell}" != shell ]; then TESTS="$TESTS loopdgram"; fi
if [ -z "$*" ]; then TESTS="$TESTS micaccess"; fi
if [ -z "$*" ]; then TESTS="$TESTS taskdyld"; fi
if [ -z "$*" ]; then TESTS="$TESTS sigwait"; fi
if [ -z "$*" ]; then TESTS="$TESTS cpunumber"; fi
if [ -z "$*" ]; then TESTS="$TESTS clockrate"; fi
if [ -z "$*" ]; then TESTS="$TESTS spawncred"; fi
if [ -z "$*" ]; then TESTS="$TESTS spawnsetsid"; fi
if [ -z "$*" ]; then TESTS="$TESTS socknosigpipe"; fi
if [ "${IDROID_PREPARE:-}" != skip ]; then
  # The isolated HID tests stage themselves. Only prepare the shared system
  # (which stops a running shell guest) if a test actually needs it.
  for t in $TESTS; do
    case "$t" in hidkeyboard|hidmouse|hidgamepad) continue ;; esac
    IDROID_PREPARE=only scripts/run.sh || exit 1
    break
  done
fi
failed=0
for t in $TESTS; do
  if guest_out=$(IDROID_PREPARE=skip scripts/run.sh "/usr/local/bin/$t" 2>&1) &&
     printf '%s\n' "$guest_out" | grep -q '^done$'; then
    echo "ok      $t"
    if [ "$t" = deviceid ] && printf '%s\n' "$guest_out" | grep -qx 'CFString hardware path checks passed'; then
      echo "ok      CFString hardware path checks"
    fi
  else
    echo "FAILED  $t"
    if [ "$t" = swiftapp ]; then printf '%s\n' "$guest_out" | tail -40; fi
    if [ "$t" = workgroup ]; then
      printf '%s\n' "$guest_out" | LC_ALL=C grep -Ex 'workgroup (port checks passed|check failed at line [0-9]{1,4})' || :
      # For the disposable CI guest only, compare libdispatch's call
      # sizes to the raw cases. Never print thread IDs, ports or pointers.
      if [ "${IDROID_TARGET:-}" = local ] && [ "${GITHUB_ACTIONS:-}" = true ]; then
        IDROID_PREPARE=skip scripts/run.sh --log trap /usr/local/bin/workgroup 2>&1 |
          LC_ALL=C sed -nE 's/^.* work_interval_ctl\((0|0x[0-9a-f]{1,2}), [0-9xa-f]+, [0-9xa-f]+, (0|0x[0-9a-f]{1,3})\) = ((errno )?(0|0x[0-9a-f]{1,3}))$/work interval op \1 size \2 result \3/p' |
          head -80
      fi
    fi
    failed=1
  fi
done
if [ -z "$*" ] && [ "$HOST" = 1 ]; then
  cr=$(printf '\r')
  if host_out=$(scripts/test-host.sh 2>/dev/null) &&
     printf '%s\n' "$host_out" | LC_ALL=C grep -Fxq -e done -e "done$cr"; then
    echo "ok      locktest (host)"
  else
    echo "FAILED  locktest (host)"
    failed=1
  fi
fi
exit $failed
