// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <string.h>
#include <sys/sysctl.h>

// Compare just the first item in a NUL-separated model or board list.
// No identifier, board name, property value or firmware data leaves iOS.
static BOOL profilePropertyMatches(CFTypeRef property, const char *expected, size_t size) {
  if (!property || CFGetTypeID(property) != CFDataGetTypeID() || size < 2 ||
      expected[size - 1] || strnlen(expected, size) != size - 1) return NO;
  CFDataRef bytes = (CFDataRef)property;
  CFIndex length = CFDataGetLength(bytes);
  if (length < (CFIndex)size - 1) return NO;
  const uint8_t *p = CFDataGetBytePtr(bytes);
  return !memcmp(p, expected, size - 1) && (length == (CFIndex)size - 1 || p[size - 1] == 0);
}

// The read-only IOKit interfaces are optional. Keep them out of the
// installer's load dependencies. If unavailable, report unknown.
static void checkHardwareProfile(char status[2]) {
  status[0] = status[1] = '?';
  void *kit = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_LAZY | RTLD_LOCAL);
  if (!kit) return;
  unsigned (*entry)(unsigned, const char *) = dlsym(kit, "IORegistryEntryFromPath");
  int (*release)(unsigned) = dlsym(kit, "IOObjectRelease");
  CFTypeRef (*property)(unsigned, CFStringRef, CFAllocatorRef, unsigned) =
      dlsym(kit, "IORegistryEntryCreateCFProperty");
  if (entry && release && property) {
    char machine[64], board[64];
    size_t m = sizeof machine, b = sizeof board;
    BOOL matches = !sysctlbyname("hw.machine", machine, &m, NULL, 0) && m <= sizeof machine &&
                   !sysctlbyname("hw.model", board, &b, NULL, 0) && b <= sizeof board;
    const char *paths[] = {"IODeviceTree:/", "IOService:/AppleARMPE", "IODeviceTree:/chosen",
                           "IODeviceTree:/product", "IOService:/IOResources",
                           "IOService:/IOResources/IOPMrootDomain", "IOService:/IOResources/IOKitDiagnostics",
                           "IOService:/IOResources/IOCoreSurfaceRoot"};
    BOOL found = YES;
    for (size_t i = 0; i < sizeof paths / sizeof *paths; ++i) {
      unsigned node = entry(0, paths[i]);
      if (!node) {
        found = NO;
        if (i < 2) matches = NO;
        continue;
      }
      if (i < 2 && matches) {
        CFTypeRef model = property(node, CFSTR("model"), NULL, 0);
        CFTypeRef compatible = property(node, CFSTR("compatible"), NULL, 0);
        matches = profilePropertyMatches(model, machine, m) && profilePropertyMatches(compatible, board, b);
        if (model) CFRelease(model);
        if (compatible) CFRelease(compatible);
      }
      release(node);
    }
    status[0] = matches ? '+' : '-';
    status[1] = found ? '+' : '-';
  }
  dlclose(kit);
}
