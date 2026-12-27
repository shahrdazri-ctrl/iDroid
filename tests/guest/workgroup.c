// SPDX-License-Identifier: GPL-3.0-or-later

// Work groups and thread policies, as CoreAudio uses them when the audio server starts:
// a work group is a work interval in the kernel with a port that names it (libdispatch
// traps if the port does not answer as one), and thread_policy_get's "default" flag tells
// a real-time thread from an ordinary one (the HAL asks before changing an I/O context).
#include <errno.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <mach/thread_policy.h>
#include <os/workgroup.h>
#include <pthread.h>
#include <stdio.h>
#include <unistd.h>

// Not in the iOS SDK's headers.
extern int wg_copy_port(os_workgroup_t wg, mach_port_t* out) __asm("_os_workgroup_copy_port");
extern os_workgroup_t wg_create_with_port(const char* name, mach_port_t port) __asm("_os_workgroup_create_with_port");
extern os_workgroup_t os_workgroup_interval_create_with_workload_id(const char* name, const char* workload_id,
                                                                    os_clockid_t clock, os_workgroup_attr_t attr);

static int bad;
static void check_at(int ok, const char* what, int line) {
  printf("  %s: %s\n", what, ok ? "ok" : "WRONG");
  if (!ok) fprintf(stderr, "workgroup check failed at line %d\n", line);
  bad += !ok;
}
#define check(ok, what) check_at((ok), (what), __LINE__)

// Exercise Darwin's work_interval_ctl validation without libdispatch
// turning an invalid join into a client crash. Operation numbers and
// parameter sizes follow XNU bsd/sys/work_interval.h.
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
extern int syscall(int, ...);
static int interval_ctl(unsigned op, uint64_t id, void* p, size_t n) {
  return syscall(499, op, id, p, n) < 0 ? errno : 0;
}
#pragma clang diagnostic pop

static void invalid_groups(void) {
  struct { uint64_t id; mach_port_t port; uint32_t flags; } info = {0, 0, 1};
  uint64_t timing[5] = {0};
  // os_workgroup_interval_start in the iOS guest calls operation 6
  // with a 96-byte argument, separate from the older NOTIFY above.
  uint64_t instance[12] = {0};
  check(interval_ctl(4, 1, &info, sizeof info) == EINVAL, "create refuses an existing id");
  check(interval_ctl(5, mach_task_self(), NULL, 0) == EINVAL, "task port cannot join a work group");
  check(interval_ctl(4, 0, &info, sizeof info) == 0 && MACH_PORT_VALID(info.port), "make joinable interval");
  if (!MACH_PORT_VALID(info.port)) return;
  check(interval_ctl(3, info.id, timing, sizeof timing) == EINVAL, "no notification before the first join");
  check(interval_ctl(6, info.id, instance, sizeof instance) == EINVAL, "no interval start before the first join");
  check(interval_ctl(5, info.port, &info, 0) == EINVAL, "join has no parameter buffer");
  check(interval_ctl(5, info.port, NULL, 0) == 0, "join a live work group");
  check(interval_ctl(3, info.id + 1, timing, sizeof timing) == EINVAL, "notification must name the joined interval");
  check(interval_ctl(3, info.id, timing, sizeof timing) == 0, "notify on a joined render thread");
  check(interval_ctl(3, info.id, timing, sizeof timing - 1) == EINVAL, "no partial audio notification");
  check(interval_ctl(3, info.id, (void*)1, sizeof timing) == EFAULT, "notification requires readable times");
  check(interval_ctl(6, info.id, instance, sizeof instance - 1) == EINVAL, "no partial interval instance");
  check(interval_ctl(6, info.id, (void*)1, sizeof instance) == EFAULT, "interval instance must be readable");
  check(interval_ctl(10, info.port, timing, 31) == EINVAL, "name needs a full buffer");
  check(interval_ctl(11, info.port, timing, 4) == EINVAL, "workload needs a full header");
  check(interval_ctl(5, 0, NULL, 0) == 0, "leave with the null port");
  check(interval_ctl(3, info.id, timing, sizeof timing) == EINVAL, "no notification after leaving");
  check(mach_port_deallocate(mach_task_self(), info.port) == KERN_SUCCESS, "release the last work group port");
  check(interval_ctl(5, info.port, NULL, 0) == EINVAL, "cannot join a released group");

  info.flags = 0;
  check(interval_ctl(4, 0, &info, sizeof info) == 0 && !info.port, "private group implicitly joins its creator");
  check(interval_ctl(4, 0, &info, sizeof info) == EALREADY, "private groups cannot nest");
  check(interval_ctl(3, info.id, timing, sizeof timing) == 0, "creator can post timing");
  check(interval_ctl(2, info.id + 1, NULL, 0) == EINVAL, "cannot destroy an unrelated group");
  check(interval_ctl(2, info.id, NULL, 0) == 0, "destroy on the creator");
  check(interval_ctl(2, info.id, NULL, 0) == EINVAL, "cannot destroy twice");
}

static void* member(void* p) {
  // A zero answer here used to make audio clients skip the join and
  // trap on their first interval (GarageBand, #2176). Exercise the same
  // decision on the rendering thread, then a second buffer on that thread.
  int usable = os_workgroup_max_parallel_threads((os_workgroup_t)p, NULL) >= 1;
  check(usable, "audio member has render capacity");
  if (!usable) return NULL;
  os_workgroup_join_token_s token;
  int r = os_workgroup_join((os_workgroup_t)p, &token);
  check(r == 0, "a thread joins the work group");
  if (r != 0) return NULL;
  mach_timebase_info_data_t tb;
  int clock_ok = mach_timebase_info(&tb) == KERN_SUCCESS && tb.numer && tb.denom;
  check(clock_ok, "audio interval clock");
  if (clock_ok) {
    os_workgroup_interval_t interval = (os_workgroup_interval_t)p;
    uint64_t ticks = (256ull * 1000000000ull / 48000) * tb.denom / tb.numer;
    for (int i = 0; i < 2; ++i) {
      uint64_t start = mach_absolute_time();
      r = os_workgroup_interval_start(interval, start, start + ticks, NULL);
      check(r == 0, "begin a 256-frame audio buffer");
      if (r) break;
      r = os_workgroup_interval_update(interval, start + 2 * ticks, NULL);
      check(r == 0, "extend the buffer deadline");
      r = os_workgroup_interval_finish(interval, NULL);
      check(r == 0, "finish the audio buffer");
      if (r) break;
    }
  }
  os_workgroup_leave((os_workgroup_t)p, &token);
  return NULL;
}

int main(void) {
  invalid_groups();
  if (!bad) puts("workgroup port checks passed");
  fflush(stdout);
  os_workgroup_t wg = os_workgroup_interval_create_with_workload_id("test", "com.apple.coreaudio.hal.iothread",
                                                                    OS_CLOCK_MACH_ABSOLUTE_TIME, NULL);
  check(wg != NULL, "work group with a workload id");
  if (wg) {
    check(os_workgroup_max_parallel_threads(wg, NULL) >= 1, "max parallel threads");
    mach_port_t port = MACH_PORT_NULL;
    check(wg_copy_port(wg, &port) == 0 && MACH_PORT_VALID(port), "its port");
    check(wg_create_with_port("copy", port) != NULL, "a work group from the port");
    check(wg_create_with_port("not one", mach_task_self()) == NULL, "none from a port that is no work interval");
    pthread_t t;
    if (pthread_create(&t, NULL, member, wg) == 0)
      pthread_join(t, NULL);
    else
      check(0, "create audio member");
  }

  // An ordinary thread: timeshare, and not "the default" (which THREAD_EXTENDED_POLICY
  // reports only for real-time threads); its time constraint is the default one.
  mach_port_t self = mach_thread_self();
  boolean_t is_default = FALSE;
  mach_msg_type_number_t n = THREAD_EXTENDED_POLICY_COUNT;
  thread_extended_policy_data_t ex = {9};
  kern_return_t kr = thread_policy_get(self, THREAD_EXTENDED_POLICY, (thread_policy_t)&ex, &n, &is_default);
  check(kr == KERN_SUCCESS && n == THREAD_EXTENDED_POLICY_COUNT && ex.timeshare == 1 && !is_default,
        "extended policy: timeshare, not default");
  is_default = FALSE;
  n = THREAD_TIME_CONSTRAINT_POLICY_COUNT;
  thread_time_constraint_policy_data_t tc = {9, 9, 9, 9};
  kr = thread_policy_get(self, THREAD_TIME_CONSTRAINT_POLICY, (thread_policy_t)&tc, &n, &is_default);
  check(kr == KERN_SUCCESS && n == THREAD_TIME_CONSTRAINT_POLICY_COUNT && is_default && tc.period == 0 && tc.preemptible == 1,
        "time constraint: the default");
  thread_time_constraint_policy_data_t requested = {128000, 24000, 96000, 1};
  kr = thread_policy_set(self, THREAD_TIME_CONSTRAINT_POLICY, (thread_policy_t)&requested,
                         THREAD_TIME_CONSTRAINT_POLICY_COUNT);
  check(kr == KERN_SUCCESS, "request audio thread policy");
  is_default = FALSE;
  n = THREAD_EXTENDED_POLICY_COUNT;
  kr = thread_policy_get(self, THREAD_EXTENDED_POLICY, (thread_policy_t)&ex, &n, &is_default);
  check(kr == KERN_SUCCESS && is_default, "real-time thread has no extended policy");
  is_default = FALSE;
  n = THREAD_TIME_CONSTRAINT_POLICY_COUNT;
  kr = thread_policy_get(self, THREAD_TIME_CONSTRAINT_POLICY, (thread_policy_t)&tc, &n, &is_default);
  check(kr == KERN_SUCCESS && !is_default && tc.period == requested.period &&
        tc.computation == requested.computation && tc.constraint == requested.constraint && tc.preemptible,
        "audio constraint round trip");
  ex.timeshare = TRUE;
  kr = thread_policy_set(self, THREAD_EXTENDED_POLICY, (thread_policy_t)&ex, THREAD_EXTENDED_POLICY_COUNT);
  check(kr == KERN_SUCCESS, "reset timeshare");
  is_default = FALSE;
  n = THREAD_TIME_CONSTRAINT_POLICY_COUNT;
  kr = thread_policy_get(self, THREAD_TIME_CONSTRAINT_POLICY, (thread_policy_t)&tc, &n, &is_default);
  check(kr == KERN_SUCCESS && is_default && tc.period == 0, "time constraint cleared");
  n = 4;
  int words[4];
  check(thread_policy_get(self, 99, (thread_policy_t)words, &n, &is_default) == KERN_INVALID_ARGUMENT, "unknown flavor refused");

  printf(bad ? "FAILED\n" : "done\n");
  return 0;
}
