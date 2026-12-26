// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only provider for the synthetic iPhone. The service may redirect
// stderr to /dev/null. Mark each lifecycle stage in a fixed-size result
// created by the session runner, without storing pixels or guest messages.
#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

enum {
  stage_loaded, stage_factory, stage_madeDevice, stage_configured, stage_requested, stage_missingOutputs,
  stage_opening, stage_opened, stage_firstFrame, stageCount
};

static void markCameraStage(unsigned stage) {
  int saved = errno;
  int fd = open("/private/var/idroid/session-capture", O_WRONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
  if (fd >= 0) {
    struct stat st;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size == stageCount && stage < stageCount)
      (void)pwrite(fd, "+", 1, stage);
    close(fd);
  }
  errno = saved;
}

#define CAMERA_STAGE(name) markCameraStage(stage_##name)
#include "../../guest/camera/provider.m"
