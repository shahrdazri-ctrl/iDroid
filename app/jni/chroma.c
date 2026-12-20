// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <stdint.h>

// Compare the starts of two live direct views, accounting for crop offsets.
// Never read across a plane boundary or keep a pointer after the JNI call.
JNIEXPORT jint JNICALL Java_dev_idroid_panel_CameraYuv_chromaOrder(
    JNIEnv* env, jclass type, jobject u, jint up, jobject v, jint vp) {
  (void)type;
  uintptr_t a = (uintptr_t)(*env)->GetDirectBufferAddress(env, u);
  uintptr_t b = (uintptr_t)(*env)->GetDirectBufferAddress(env, v);
  if (!a || !b || up < 0 || vp < 0) return 0;
  a += (uintptr_t)up;
  b += (uintptr_t)vp;
  return b == a + 1 ? 1 : a == b + 1 ? -1 : 0;
}
