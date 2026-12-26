// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only provider for the synthetic iPhone. The service may redirect
// stderr to /dev/null. Mark each lifecycle stage in a fixed-size result
// created by the session runner, without storing pixels or guest messages.
#include <errno.h>
#include <fcntl.h>
#include <stdatomic.h>
#include <sys/stat.h>
#include <unistd.h>

enum {
  stage_loaded, stage_factory, stage_madeDevice, stage_configured, stage_requested, stage_missingOutputs,
  stage_opening, stage_opened, stage_firstFrame, stage_deviceProperties, stage_clock, stage_streamArray,
  stage_readStream, stage_streamProperties, stage_formats, stage_madeFormat, stage_writeStream,
  stage_choseFormat, stage_rejectedFormat, stage_invalidatedStream, stage_invalidatedDevice,
  stage_unsupportedStream, stage_unsupportedDevice, stage_frameRate, stage_lensProperties, stageCount
};

static void markCameraStage(unsigned stage) {
  // A graph that keeps retrying a property can make tens of thousands
  // of requests. Touch the result file only once per stage per process.
  static _Atomic(unsigned) recorded;
  _Static_assert(stageCount <= 8 * sizeof(unsigned), "camera marker mask");
  if (stage >= stageCount) return;
  unsigned mask = 1U << stage;
  if (atomic_fetch_or_explicit(&recorded, mask, memory_order_relaxed) & mask) return;
  int saved = errno;
  int written = 0;
  int fd = open("/private/var/idroid/session-capture", O_WRONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
  if (fd >= 0) {
    struct stat st;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size == stageCount)
      written = pwrite(fd, "+", 1, stage) == 1;
    close(fd);
  }
  if (!written) atomic_fetch_and_explicit(&recorded, ~mask, memory_order_relaxed);
  errno = saved;
}

#define CAMERA_STAGE(name) markCameraStage(stage_##name)
#define IDROID_CAMERA_TEST_LENSES 1
#include "../../guest/camera/provider.m"
