// SPDX-License-Identifier: GPL-3.0-or-later
// Disposable ARM64 emulator only. Supply two immutable pictures to the APK's
// real SurfaceControl listener, without a Vulkan driver or guest firmware.
#include "../../kernel/display_link.h"
#include <android/hardware_buffer.h>
#include <jni.h>
#include <poll.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define SESSION(name) Java_dev_idroid_panel_DisplaySession_##name

JNIEXPORT jint JNICALL SESSION(connectDisplay)(JNIEnv* env, jclass cls) {
  const struct sockaddr_un address = {.sun_family = AF_UNIX, .sun_path = "\0" IDROID_DISPLAY_LINK_NAME};
  const socklen_t n = offsetof(struct sockaddr_un, sun_path) + sizeof(IDROID_DISPLAY_LINK_NAME);
  int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (fd < 0) return -1;
  struct ucred peer;
  socklen_t size = sizeof peer;
  if (!connect(fd, (const struct sockaddr*)&address, n) &&
      !getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) && size == sizeof peer &&
      peer.uid == getuid() && peer.pid == getpid()) return fd;
  close(fd);
  return -1;
}

static int send_packet(int fd, struct DisplayPacket packet) {
  return send(fd, &packet, sizeof packet, MSG_NOSIGNAL) == sizeof packet;
}

JNIEXPORT jboolean JNICALL SESSION(prepare)(JNIEnv* env, jclass cls, jint fd) {
  for (unsigned id = 1; id <= 2; ++id) {
    AHardwareBuffer_Desc d = {
        .width = 1080, .height = 2316, .layers = 1, .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN};
    AHardwareBuffer* buffer = NULL;
    if (AHardwareBuffer_allocate(&d, &buffer)) return JNI_FALSE;
    AHardwareBuffer_describe(buffer, &d);
    void* data = NULL;
    int ok = 0;
    if (!AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &data)) {
      for (unsigned y = 0; y < d.height; ++y) {
        uint32_t* row = (uint32_t*)data + y * d.stride;
        for (unsigned x = 0; x < d.width; ++x) row[x] = id == 1 ? 0xff864322u : 0xff227854u;
      }
      ok = !AHardwareBuffer_unlock(buffer, NULL) &&
           send_packet(fd, (struct DisplayPacket){kDisplayBuffer, id, 0, d.width, d.height}) &&
           !AHardwareBuffer_sendHandleToUnixSocket(buffer, fd);
    }
    AHardwareBuffer_release(buffer);
    if (!ok) return JNI_FALSE;
  }
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL SESSION(present)(JNIEnv* env, jclass cls, jint fd, jint sequence) {
  // Request completed releases. The listener waits for any fence instead
  // of forwarding the descriptor to this small test producer.
  return send_packet(fd, (struct DisplayPacket){kDisplayFrame, (sequence & 1) ? 1u : 2u, 0,
                                                (uint32_t)sequence, kDisplayGlassTime});
}

JNIEXPORT jstring JNICALL SESSION(nextEvent)(JNIEnv* env, jclass cls, jint fd) {
  struct pollfd p = {fd, POLLIN, 0};
  struct DisplayPacket event;
  char label[64];
  if (poll(&p, 1, 5000) <= 0 || !(p.revents & POLLIN) ||
      recv(fd, &event, sizeof event, MSG_TRUNC) != sizeof event) return NULL;
  if (event.magic == kDisplayShowing && event.c == kDisplayVersion) {
    if (event.a) return (*env)->NewStringUTF(env, "visible");
    if (event.d & kDisplayShowingHidden) return (*env)->NewStringUTF(env, "hidden");
  } else if (event.magic == kDisplayOnGlass || (event.magic == kDisplayReleased && !event.b)) {
    snprintf(label, sizeof label, "%s %u", event.magic == kDisplayOnGlass ? "shown" : "released", event.a);
    return (*env)->NewStringUTF(env, label);
  } else if (event.magic == kDisplayRefresh || event.magic == kDisplaySlack) {
    return (*env)->NewStringUTF(env, "timing");
  }
  return (*env)->NewStringUTF(env, "unexpected");
}
