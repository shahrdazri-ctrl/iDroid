// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the actual ikernel reader as an ordinary Android app UID.
// Only the disposable test package links this JNI wrapper.
#include <jni.h>
#include <sys/un.h>
#include <unistd.h>
#include "../../kernel/dns_proxy.h"

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_idroid_panel_NetworkSession_answers(JNIEnv* env, jclass, jstring host) {
  const char* name = env->GetStringUTFChars(host, nullptr);
  if (!name) return nullptr;
  IdroidDnsAddresses addresses{};
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  bool connected = false;
  if (fd >= 0) {
    timeval timeout{5, 0};
    sockaddr_un server{AF_UNIX, "/dev/socket/dnsproxyd"};
    if (!setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout) &&
        !setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) &&
        !connect(fd, reinterpret_cast<sockaddr*>(&server), sizeof server)) {
      connected = true;
      size_t n = 0;
      idroid::trap::query_dnsproxyd_stream(fd, name, strlen(name), reinterpret_cast<uint8_t*>(addresses.v4),
                                         sizeof addresses.v4, &n, &addresses);
      addresses.n4 = n / 4;
    }
    close(fd);
  }
  env->ReleaseStringUTFChars(host, name);
  if (!connected) return nullptr;
  jbyteArray bytes = env->NewByteArray(sizeof addresses);
  if (bytes) env->SetByteArrayRegion(bytes, 0, sizeof addresses, reinterpret_cast<const jbyte*>(&addresses));
  return bytes;
}
