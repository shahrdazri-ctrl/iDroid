// SPDX-License-Identifier: GPL-3.0-or-later
// The retiring speaker listener can still own the port when audiomxd opens
// its replacement. Use real record and loopback sockets, no guest or audio device.
// Build with kernel/hostlink.cpp and -ffunction-sections -fdata-sections -Wl,--gc-sections.
#include <arpa/inet.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "../../kernel/hostlink.h"
#include "../../kernel/speaker_output.h"

namespace idroid {
namespace identity { bool mac() { return false; } }
void logf(const char*, ...) {}

// Join the link thread in the test instead of detaching it.
pthread_t link_thread;
int create_host_thread(pthread_t* t, const pthread_attr_t*, void* (*fn)(void*), void* arg) {
  int err = pthread_create(t, nullptr, fn, arg);
  if (!err) link_thread = *t;
  return err;
}
}  // namespace idroid

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL: %s\n", what);
    exit(1);
  }
}

static constexpr uint32_t format[] = {0x55414449, 48000, 2, 16};

static void check_output() {
  idroid::hostlink::SpeakerOutput output;
  // The direct path must use the caller's bytes. A short stream write
  // can split a sample, so queue the exact suffix and only that suffix.
  uint8_t first[] = {1, 2, 3, 4, 5, 6, 7, 8};
  uint8_t second[] = {9, 10, 11, 12};
  int calls = 0;
  auto send = [&](const uint8_t* bytes, size_t size) -> ssize_t {
    if (++calls == 1) {
      check(bytes == first && size == 8, "direct audio without a staging copy");
      errno = EINTR;
      return -1;
    }
    if (calls == 2) {
      check(bytes == first && size == 8, "retry interrupted write");
      return 3;
    }
    check(bytes == first + 3 && size == 5, "short write advances exactly once");
    errno = EAGAIN;
    return -1;
  };
  check(output.push(first, sizeof first, send) && output.size() == 5, "retain unsent suffix");
  memset(first, 0, sizeof first);
  check(output.push(second, sizeof second, send) && calls == 3 && output.size() == 9,
        "preserve order during backpressure");
  memset(second, 0, sizeof second);
  auto slow = [&](const uint8_t* bytes, size_t size) -> ssize_t {
    if (++calls == 4) {
      check(size == 9 && bytes[0] == 4 && bytes[8] == 12, "queued PCM independent of reused receive buffer");
      return 7;
    }
    errno = EWOULDBLOCK;
    return -1;
  };
  check(output.flush(slow) && output.size() == 2, "keep partial queue head");
  uint8_t next[] = {13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28};
  check(output.push(next, sizeof next, send) && calls == 5, "new cycle follows partial head");
  check(output.flush([](const uint8_t* bytes, size_t size) -> ssize_t {
    check(size == 18, "queued PCM has the correct size");
    for (size_t i = 0; i < size; ++i) check(bytes[i] == 11 + i, "PCM order after partial progress");
    return static_cast<ssize_t>(size);
  }) && output.empty(), "complete drain");
  check(!output.push(next, sizeof next, [](const uint8_t*, size_t) -> ssize_t { errno = EPIPE; return -1; }),
        "drop broken client");
  check(output.push(next, sizeof next, [](const uint8_t*, size_t) -> ssize_t { errno = EAGAIN; return -1; }),
        "delayed client");
  check(!output.flush([](const uint8_t*, size_t) -> ssize_t { return 0; }), "zero send ends client");
  output.clear();
  check(output.empty() && output.push(next, sizeof next, [&](const uint8_t* bytes, size_t size) -> ssize_t {
    check(bytes == next && size == sizeof next, "fresh client gets no stale samples");
    return static_cast<ssize_t>(size);
  }) && output.empty(), "direct path after handoff");
  puts("speaker direct write, partial queue and errors: ok");
}

static int open_speaker() {
  int speaker = idroid::hostlink::audio_open(true);
  check(speaker >= 0 && write(speaker, format, sizeof format) == sizeof format, "speaker format");
  // Wait until the server has consumed the format, hence tried its first bind.
  int queued;
  do {
    check(ioctl(speaker, TIOCOUTQ, &queued) == 0, "speaker queue");
    if (queued) usleep(1000);
  } while (queued);
  return speaker;
}

static void close_speaker(int speaker) {
  close(speaker);
  check(pthread_join(idroid::link_thread, nullptr) == 0, "speaker shutdown");
}

static void check_format(int client) {
  uint32_t header[4];
  check(recv(client, header, sizeof header, MSG_WAITALL) == sizeof header && !memcmp(header, format, sizeof format),
        "format on connect");
}

static void check_record(int speaker, int client, uint32_t tag) {
  uint32_t samples[1024] = {tag}, received[1024];
  check(write(speaker, samples, sizeof samples) == sizeof samples, "guest write");
  check(recv(client, received, sizeof received, MSG_WAITALL) == sizeof received &&
            !memcmp(received, samples, sizeof samples), "PCM");
}

// A reader can stall while the guest stops a short sound. Small records
// fill a Unix stream's socket accounting while the PCM stays below the
// link's 200 ms lag allowance, even if the whole sound needs queueing.
static void check_last_samples(int speaker, int client, bool read_back) {
  uint32_t samples[1200][6], received[1200][6];
  check(fcntl(speaker, F_SETFL, 0) == 0, "let the test producer wait for the record socket");
  for (uint32_t i = 0; i < 1200; ++i) {
    for (uint32_t j = 0; j < 6; ++j) samples[i][j] = i * 6 + j;
    check(write(speaker, samples[i], sizeof samples[i]) == sizeof samples[i], "short sound packet");
  }
  check(shutdown(speaker, SHUT_WR) == 0, "end of guest sound");
  if (!read_back) return;
  usleep(30000);
  ssize_t n = recv(client, received, sizeof received, MSG_WAITALL);
  if (n != sizeof received) fprintf(stderr, "received %zd of %zu final PCM bytes\n", n, sizeof received);
  check(n == sizeof received && !memcmp(samples, received, sizeof samples), "queued PCM at speaker EOF");
  puts("speaker delayed reader at EOF: ok");
}

// The app's private connection must stay usable across TCP retries.
static void check_private_connection() {
  using namespace idroid::hostlink;
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  std::string dir = tmp;
  dir += "/audiolink-XXXXXX";
  check(mkdtemp(dir.data()) != nullptr, "private directory");
  const std::string path = dir + "/audio.sock";
  sockaddr_un un{};
  un.sun_family = AF_UNIX;
  check(path.size() < sizeof un.sun_path, "private socket path");
  strcpy(un.sun_path, path.c_str());
  // Android can allow shell to create files here but deny pathname sockets.
  // Probe independently so a failure in the actual listener still fails the test.
  int probe = socket(AF_UNIX, SOCK_STREAM, 0);
  check(probe >= 0, "private probe socket");
  if (bind(probe, reinterpret_cast<sockaddr*>(&un), sizeof un) != 0) {
    check(errno == EACCES || errno == EPERM, "private probe bind");
    close(probe);
    check(rmdir(dir.c_str()) == 0, "probe cleanup");
    puts("skip private audio: pathname sockets denied in test directory");
    return;
  }
  close(probe);
  check(unlink(path.c_str()) == 0, "remove probe socket");
  g_audio_socket = path.c_str();
  int speaker = open_speaker();
  int local = socket(AF_UNIX, SOCK_STREAM, 0);
  check(local >= 0 && connect(local, reinterpret_cast<sockaddr*>(&un), sizeof un) == 0, "private connect");
  check_format(local);
  check_record(speaker, local, 1);
  usleep(600000);  // Keep the old port occupied through one more attempt.
  check_record(speaker, local, 2);
  check_last_samples(speaker, local, true);
  close(local);
  close_speaker(speaker);
  // A client which never drains the stream must not pin the link thread.
  // The test alarm also covers the join with the reader still open.
  speaker = open_speaker();
  local = socket(AF_UNIX, SOCK_STREAM, 0);
  check(local >= 0 && connect(local, reinterpret_cast<sockaddr*>(&un), sizeof un) == 0, "private reconnect");
  check_format(local);
  check_last_samples(speaker, local, false);
  close_speaker(speaker);
  close(local);
  g_audio_socket = nullptr;
  check(unlink(path.c_str()) == 0 && unlink((path + ".lock").c_str()) == 0 && rmdir(dir.c_str()) == 0, "cleanup");

  puts("private audio across TCP retries: ok");
}

static void check_burst_256(int speaker, int client) {
  // 24 consecutive 256-frame stereo PCM16 cycles (128 ms, below kSpeakerLagMs = 200 ms)
  // written non-blocking without pauses must arrive intact with zero EAGAIN drops.
  constexpr int kCycles = 24;
  constexpr size_t kCycleInts = 256;  // 256 frames * 2 ch * 2 bytes = 1024 bytes = 256 uint32_t
  uint32_t sent[kCycles][kCycleInts];
  uint32_t got[kCycles][kCycleInts];
  for (int c = 0; c < kCycles; ++c) {
    for (size_t i = 0; i < kCycleInts; ++i) sent[c][i] = (static_cast<uint32_t>(c) << 16) | static_cast<uint32_t>(i);
    ssize_t w = write(speaker, sent[c], sizeof sent[c]);
    check(w == static_cast<ssize_t>(sizeof sent[c]), "256-frame burst write without EAGAIN");
  }
  check(recv(client, got, sizeof got, MSG_WAITALL) == static_cast<ssize_t>(sizeof got) &&
            !memcmp(sent, got, sizeof sent),
        "256-frame burst received intact");
  puts("speaker 256-frame nonblocking burst: ok");
}

int main() {
  using namespace idroid::hostlink;
  check_output();
  alarm(8);
  unsetenv("IDROID_PANEL_BIND");
  sockaddr_in sa{};
  sa.sin_family = AF_INET;
  sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  auto* addr = reinterpret_cast<sockaddr*>(&sa);
  socklen_t len = sizeof sa;
  int old = socket(AF_INET, SOCK_STREAM, 0);
  check(old >= 0 && bind(old, addr, len) == 0 && listen(old, 1) == 0 && getsockname(old, addr, &len) == 0,
        "old listener");
  g_port = 0;
  close_speaker(open_speaker());
  g_port = ntohs(sa.sin_port) - 1;
  close_speaker(open_speaker());  // EOF during a pending retry must still end the link.
  check_private_connection();

  int speaker = open_speaker();
  close(old);

  for (int round = 0; round < 2; ++round) {
    int client = -1;
    for (int i = 0; i < 150; ++i) {
      client = socket(AF_INET, SOCK_STREAM, 0);
      check(client >= 0, "client socket");
      if (connect(client, addr, len) == 0) break;
      check(errno == ECONNREFUSED, "connect");
      close(client);
      client = -1;
      usleep(10000);
    }
    check(client >= 0, "speaker did not recover after the old listener closed");
    check_format(client);
    check_record(speaker, client, round + 3);
    if (round == 0) check_burst_256(speaker, client);
    close(client);
  }
  close_speaker(speaker);
  puts("speaker handoff and reconnect: ok");
}
