// SPDX-License-Identifier: GPL-3.0-or-later
// Synthetic Mach-O headers. See guest/installer/ipa_image.h for layout references.
#include "../../guest/installer/ipa_bundle.h"
#include <assert.h>
#include <stdio.h>

static bool available(void *context, const char *name, bool runPath) {
  assert(!runPath);
  assert(!strcmp(name, "@loader_path/Frameworks/A"));
  return context != NULL;
}

static void writeImage(const char *path, const void *data, size_t size) {
  FILE *f = fopen(path, "wb");
  assert(f && fwrite(data, 1, size, f) == size && !fclose(f));
}

// Exercise realpath, file-backed mappings and the entire bundle walk in the guest.
static void checkBundle(uint32_t os) {
  const char *tmp = getenv("TMPDIR");
  char app[256];
  assert(snprintf(app, sizeof app, "%s/ipaimage.XXXXXX", tmp && *tmp ? tmp : "/tmp") < (int)sizeof app);
  assert(mkdtemp(app));
  char runner[300], library[300];
  snprintf(runner, sizeof runner, "%s/Runner", app);
  snprintf(library, sizeof library, "%s/Runner.debug.dylib", app);
  uint32_t mainImage[32] = {0xfeedfacf, 0x100000c, 0, 2, 2, 96, 0, 0, 12, 56, 24};
  uint8_t *bytes = (uint8_t *)mainImage;
  strcpy((char *)bytes + 56, "@rpath/Runner.debug.dylib");
  mainImage[22] = 0x8000001c;
  mainImage[23] = 40;
  mainImage[24] = 12;
  strcpy((char *)bytes + 100, "@executable_path");
  writeImage(runner, bytes, sizeof mainImage);
  struct IpaProblem problem;
  assert(ipaBundle(app, runner, os, &problem) == IPA_LIBRARY);
  assert(!strcmp(problem.owner, "Runner") && !strcmp(problem.library, "Runner.debug.dylib"));
  uint32_t dylib[] = {0xfeedfacf, 0x100000c, 0, 6, 0, 0, 0, 0};
  writeImage(library, dylib, sizeof dylib);
  assert(ipaBundle(app, runner, os, &problem) == IPA_OK);
  assert(!unlink(library) && !unlink(runner) && !rmdir(app));
}

int main(void) {
  const uint32_t os = 27 << 16;
  uint32_t image[24] = {0xfeedfacf, 0x100000c, 0, 2, 1, 24, 0, 0, 0x32, 24, 2, 16 << 16};
  uint8_t *p = (uint8_t *)image;
  assert(ipaImage(p, 56, os, IPA_EXECUTABLE, available, NULL) == IPA_OK);
  image[10] = 7;
  assert(ipaImage(p, 56, os, IPA_EXECUTABLE, available, NULL) == IPA_PLATFORM);
  image[10] = 2;
  image[11] = 99 << 16;
  assert(ipaImage(p, 56, os, IPA_EXECUTABLE, available, NULL) == IPA_NEWER);
  image[3] = 6;
  assert(ipaImage(p, 56, os, IPA_EXECUTABLE, available, NULL) == IPA_TYPE);
  image[3] = 2;
  image[8] = 0x2c;
  image[12] = 1;
  assert(ipaImage(p, 56, os, IPA_EXECUTABLE, available, NULL) == IPA_ENCRYPTED);
  image[8] = 12;
  image[5] = image[9] = 56;
  image[10] = 24;
  strcpy((char *)p + 56, "@loader_path/Frameworks/A");
  assert(ipaImage(p, 88, os, IPA_EXECUTABLE, available, NULL) == IPA_LIBRARY);
  assert(ipaImage(p, 88, os, IPA_EXECUTABLE, available, p) == IPA_OK);
  image[8] = 0x80000018;
  assert(ipaImage(p, 88, os, IPA_EXECUTABLE, available, NULL) == IPA_OK);
  uint8_t fat[28 + 88] = {0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 1, 1, 0, 0, 12, [19] = 28, [23] = 88};
  memcpy(fat + 28, p, 88);
  assert(ipaImage(fat, sizeof fat, os, IPA_EXECUTABLE, available, NULL) == IPA_OK);
  fat[23] = 40;
  assert(ipaImage(fat, sizeof fat, os, IPA_EXECUTABLE, available, NULL) == IPA_SHORT);
  // Both records must describe independent slices, in either file order.
  uint8_t pair[48 + 176] = {0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 2};
  fat[23] = 88;
  memcpy(pair + 8, fat + 8, 20);
  memcpy(pair + 28, fat + 8, 20);
  pair[19] = 136;
  pair[39] = 48;
  memcpy(pair + 48, p, 88);
  memcpy(pair + 136, p, 88);
  assert(ipaImage(pair, sizeof pair, os, IPA_EXECUTABLE, available, NULL) == IPA_OK);
  pair[39] = 136;
  assert(ipaImage(pair, sizeof pair, os, IPA_EXECUTABLE, available, NULL) == IPA_SHORT);
  checkBundle(os);
  puts("done");
}
