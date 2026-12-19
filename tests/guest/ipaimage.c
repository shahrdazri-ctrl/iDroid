// SPDX-License-Identifier: GPL-3.0-or-later
// Synthetic Mach-O headers. See guest/installer/ipa_image.h for layout references.
#include "../../guest/installer/ipa_image.h"
#include <assert.h>
#include <stdio.h>

static bool available(void *context, const char *name) {
  assert(!strcmp(name, "@loader_path/Frameworks/A"));
  return context != NULL;
}

int main(void) {
  const uint32_t os = 27 << 16;
  uint32_t image[24] = {0xfeedfacf, 0x100000c, 0, 2, 1, 24, 0, 0, 0x32, 24, 2, 16 << 16};
  uint8_t *p = (uint8_t *)image;
  assert(ipaImage(p, 56, os, available, NULL) == IPA_OK);
  image[10] = 7;
  assert(ipaImage(p, 56, os, available, NULL) == IPA_PLATFORM);
  image[10] = 2;
  image[11] = 99 << 16;
  assert(ipaImage(p, 56, os, available, NULL) == IPA_NEWER);
  image[3] = 6;
  assert(ipaImage(p, 56, os, available, NULL) == IPA_TYPE);
  image[3] = 2;
  image[8] = 0x2c;
  image[12] = 1;
  assert(ipaImage(p, 56, os, available, NULL) == IPA_ENCRYPTED);
  image[8] = 12;
  image[5] = image[9] = 56;
  image[10] = 24;
  strcpy((char *)p + 56, "@loader_path/Frameworks/A");
  assert(ipaImage(p, 88, os, available, NULL) == IPA_LIBRARY);
  assert(ipaImage(p, 88, os, available, p) == IPA_OK);
  image[8] = 0x80000018;
  assert(ipaImage(p, 88, os, available, NULL) == IPA_OK);
  uint8_t fat[28 + 88] = {0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 1, 1, 0, 0, 12, [19] = 28, [23] = 88};
  memcpy(fat + 28, p, 88);
  assert(ipaImage(fat, sizeof fat, os, available, NULL) == IPA_OK);
  fat[23] = 40;
  assert(ipaImage(fat, sizeof fat, os, available, NULL) == IPA_SHORT);
  // Both records must describe independent slices, in either file order.
  uint8_t pair[48 + 176] = {0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 2};
  fat[23] = 88;
  memcpy(pair + 8, fat + 8, 20);
  memcpy(pair + 28, fat + 8, 20);
  pair[19] = 136;
  pair[39] = 48;
  memcpy(pair + 48, p, 88);
  memcpy(pair + 136, p, 88);
  assert(ipaImage(pair, sizeof pair, os, available, NULL) == IPA_OK);
  pair[39] = 136;
  assert(ipaImage(pair, sizeof pair, os, available, NULL) == IPA_SHORT);
  puts("done");
}
