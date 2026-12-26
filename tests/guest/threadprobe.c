// SPDX-License-Identifier: GPL-3.0-or-later

// A completed joinable worker still has a pthread_t. Applications poll for
// kernel-thread exit with signal zero before joining and committing a batch.
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <unistd.h>

// These BSD traps are __pthread_kill and __disable_threadsignal in XNU.
// Exercise the live port while the pthread is still in its exit window.
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
static int disable_signals(void) { return syscall(331, 0); }
static int probe(int sig) { return syscall(328, pthread_mach_thread_np(pthread_self()), sig); }
#pragma clang diagnostic pop

static void* signal_worker(void* arg) {
  sigset_t block = sigmask(SIGUSR1), before = 0, after = 0, pending = 0;
  if (pthread_sigmask(SIG_BLOCK, &block, NULL) || pthread_sigmask(SIG_SETMASK, NULL, &before)) return NULL;
  if (probe(0) || probe(SIGUSR1) || sigpending(&pending) || !(pending & block)) return NULL;
  int received = 0;
  if (sigwait(&block, &received) || received != SIGUSR1) return NULL;
  if (probe(-1) != -1 || errno != EINVAL || probe(32) != -1 || errno != EINVAL) return NULL;
  if (disable_signals() || disable_signals()) return NULL;
  if (probe(0) != -1 || errno != ESRCH || probe(SIGUSR1) != -1 || errno != ESRCH) return NULL;
  if (pthread_sigmask(SIG_SETMASK, NULL, &after) || before != after) return NULL;
  if (sigpending(&pending) || (pending & block)) return NULL;
  return arg;
}

static void* run(void* arg) {
  atomic_int* finish = arg;
  while (!atomic_load(finish)) usleep(1000);
  return arg;
}

int main(void) {
  if (pthread_kill(pthread_self(), 0)) return 1;
  pthread_t worker;
  void* joined = NULL;
  if (pthread_create(&worker, NULL, signal_worker, &worker) || pthread_join(worker, &joined) ||
      joined != &worker || probe(0)) {
    puts("thread signal delivery or exit failed");
    return 1;
  }
  for (int i = 0; i < 32; ++i) {
    atomic_int finish = 0;
    pthread_t thread;
    if (pthread_create(&thread, NULL, run, &finish)) return 1;
    int live = pthread_kill(thread, 0);
    atomic_store(&finish, 1);
    int after = 0;
    for (int j = 0; j < 2000 && !after; ++j) {
      after = pthread_kill(thread, 0);
      if (!after) usleep(1000);
    }
    void* result = NULL;
    if (pthread_join(thread, &result) || result != &finish) return 1;
    if (live || after != ESRCH) {
      printf("iteration %d: signal zero returned %d live, %d after exit\n", i, live, after);
      return 1;
    }
  }
  puts("done");
  return 0;
}
