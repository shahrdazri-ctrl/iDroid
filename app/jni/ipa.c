// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include "../../guest/installer/ipa_bundle.h"

// Keep filenames as UTF-8, including supplementary Unicode characters. JNI's
// Modified UTF-8 is not the encoding of paths in Android's filesystem.
static bool ipaPath(JNIEnv *env, jbyteArray input, char *path) {
  if (!input) return false;
  jsize len = (*env)->GetArrayLength(env, input);
  if (len <= 0 || len >= PATH_MAX) return false;
  (*env)->GetByteArrayRegion(env, input, 0, len, (jbyte *)path);
  if ((*env)->ExceptionCheck(env)) return false;
  path[len] = 0;
  return !memchr(path, 0, len);
}

// Read-only preflight while the job is still private to the installer.
// The live guest checks again, including its own system version.
JNIEXPORT jbyteArray JNICALL Java_dev_idroid_panel_IpaPreflight_inspect(
    JNIEnv *env, jclass type, jbyteArray app, jbyteArray executable, jintArray audio) {
  (void)type;
  char root[PATH_MAX], binary[PATH_MAX];
  if (!ipaPath(env, app, root) || !ipaPath(env, executable, binary)) return NULL;
  struct IpaProblem problem;
  enum IpaIssue issue = ipaBundle(root, binary, 0, &problem);
  if (audio && (*env)->GetArrayLength(env, audio) == 1) {
    jint mask = (jint)problem.audio;
    (*env)->SetIntArrayRegion(env, audio, 0, 1, &mask);
    if ((*env)->ExceptionCheck(env)) return NULL;
  }
  // Leave resource limits to the authoritative check in the guest.
  if (issue == IPA_OK || issue == IPA_LIMIT) return NULL;
  const char *reason = ipaReason(issue, problem.library[0] != 0);
  if (!reason) return NULL;
  char detail[512];
  if (*problem.owner && *problem.library)
    snprintf(detail, sizeof detail, "%s [%s → %s]", reason, problem.owner, problem.library);
  else
    snprintf(detail, sizeof detail, "%s", reason);
  jsize length = (jsize)strlen(detail);
  jbyteArray result = (*env)->NewByteArray(env, length);
  if (result) (*env)->SetByteArrayRegion(env, result, 0, length, (const jbyte *)detail);
  return result;
}
