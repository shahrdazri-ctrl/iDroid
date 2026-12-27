// SPDX-License-Identifier: GPL-3.0-or-later

// Verifies per-installation device identity consistency in the guest:
// IOKit (IOPlatformExpertDevice & IODeviceTree), gethostuuid(), en0 link MAC via
// getifaddrs() / IONetworkInterface, and per-boot kern.bootsessionuuid.
#include <CoreFoundation/CoreFoundation.h>
#include <IOKit/IOKitLib.h>
#include <dlfcn.h>
#include <ifaddrs.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/sysctl.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static int bad;
static void check(int ok, const char* what) {
  printf("  %s: %s\n", what, ok ? "ok" : "WRONG");
  bad += !ok;
}

static int hex_val(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'A' && c <= 'F') return c - 'A' + 10;
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  return -1;
}

static int parse_uuid_str(const char* s, uint8_t out[16]) {
  if (!s || strlen(s) != 36) return 0;
  int bi = 0;
  for (int i = 0; i < 36;) {
    if (i == 8 || i == 13 || i == 18 || i == 23) {
      if (s[i] != '-') return 0;
      ++i;
      continue;
    }
    int hi = hex_val(s[i]);
    int lo = hex_val(s[i + 1]);
    if (hi < 0 || lo < 0 || bi >= 16) return 0;
    out[bi++] = (uint8_t)((hi << 4) | lo);
    i += 2;
  }
  return bi == 16;
}

static int get_str_prop(io_registry_entry_t entry, CFStringRef key, char* buf, size_t cap) {
  CFTypeRef ref = IORegistryEntryCreateCFProperty(entry, key, kCFAllocatorDefault, 0);
  if (!ref) return 0;
  int ok = 0;
  if (CFGetTypeID(ref) == CFStringGetTypeID()) {
    ok = CFStringGetCString((CFStringRef)ref, buf, (CFIndex)cap, kCFStringEncodingUTF8);
  }
  CFRelease(ref);
  return ok;
}

static int get_data_prop(io_registry_entry_t entry, CFStringRef key, uint8_t* buf, size_t cap, size_t* out_len) {
  CFTypeRef ref = IORegistryEntryCreateCFProperty(entry, key, kCFAllocatorDefault, 0);
  if (!ref) return 0;
  int ok = 0;
  if (CFGetTypeID(ref) == CFDataGetTypeID()) {
    CFIndex n = CFDataGetLength((CFDataRef)ref);
    if (n > 0 && (size_t)n <= cap) {
      CFDataGetBytes((CFDataRef)ref, CFRangeMake(0, n), buf);
      *out_len = (size_t)n;
      ok = 1;
    }
  }
  CFRelease(ref);
  return ok;
}

// IOKit publishes a NUL-separated list in "compatible". The first
// item is the board. Check what an app actually sees, without logging
// any property values.
static int matches_hw(io_registry_entry_t entry, CFStringRef key, const char* name) {
  uint8_t data[256];
  size_t len;
  char hw[64];
  size_t n = sizeof hw;
  return get_data_prop(entry, key, data, sizeof data, &len) &&
         sysctlbyname(name, hw, &n, NULL, 0) == 0 && n > 1 && n <= sizeof hw && hw[n - 1] == 0 &&
         strnlen((const char*)data, len) == n - 1 && !memcmp(hw, data, n - 1);
}

static void check_model(io_registry_entry_t entry) {
  check(matches_hw(entry, CFSTR("model"), "hw.machine"), "registry model matches hw.machine");
  check(matches_hw(entry, CFSTR("compatible"), "hw.model"), "registry board matches hw.model");
}

// Use the system's CFString entry points as well as the older fixed
// buffer API. The two pairs of calls use different MIG routines.
static void check_copy_paths(void) {
  io_registry_entry_t (*lookup)(mach_port_t, CFStringRef) = dlsym(RTLD_DEFAULT, "IORegistryEntryCopyFromPath");
  CFStringRef (*copy)(io_registry_entry_t, const char*) = dlsym(RTLD_DEFAULT, "IORegistryEntryCopyPath");
  if (!lookup || !copy) {
    puts("  CFString IOKit paths not exported on this system");
    return;
  }
  const int before = bad;
  const char* names[] = {"IOService:/IOResources", "IODeviceTree:/chosen", "IODeviceTree:/product"};
  for (size_t i = 0; i < sizeof names / sizeof *names; ++i) {
    CFStringRef path = CFStringCreateWithCString(NULL, names[i], kCFStringEncodingUTF8);
    io_registry_entry_t legacy = IORegistryEntryFromPath(0, names[i]);
    io_registry_entry_t found = path ? lookup(0, path) : 0;
    uint64_t first = 0, second = 0;
    check(legacy && found && !IORegistryEntryGetRegistryEntryID(legacy, &first) &&
          !IORegistryEntryGetRegistryEntryID(found, &second) && first == second, "CF and C lookup agree");
    CFStringRef result = found ? copy(found, i ? "IODeviceTree" : "IOService") : NULL;
    check(result && CFEqual(path, result), "CF hardware path round trip");
    if (result) CFRelease(result);
    if (found) IOObjectRelease(found);
    if (legacy) IOObjectRelease(legacy);
    if (path) CFRelease(path);
  }
  io_registry_entry_t absent = lookup(0, CFSTR("IOService:/NoSuchTestDevice"));
  check(!absent, "CF hardware lookup returns no device on a miss");
  if (absent) IOObjectRelease(absent);
  if (bad == before) puts("CFString hardware path checks passed");
}

static void check_resource(const char* path, const char* cls) {
  io_registry_entry_t entry = IORegistryEntryFromPath(0, path);
  io_service_t service = IOServiceGetMatchingService(0, IOServiceMatching(cls));
  uint64_t from_path = 0, from_class = 0;
  check(entry && service && !IORegistryEntryGetRegistryEntryID(entry, &from_path) &&
        !IORegistryEntryGetRegistryEntryID(service, &from_class) && from_path == from_class, path);
  if (service) IOObjectRelease(service);
  if (entry) IOObjectRelease(entry);
}

int main(void) {
  check_copy_paths();
  io_registry_entry_t resources = IORegistryEntryFromPath(0, "IOService:/IOResources");
  check(resources != 0, "IOService:/IOResources found");
  if (resources) IOObjectRelease(resources);
  check_resource("IOService:/IOResources/IOPMrootDomain", "IOPMrootDomain");
  check_resource("IOService:/IOResources/IOKitDiagnostics", "IOKitDiagnostics");
  check_resource("IOService:/IOResources/IOCoreSurfaceRoot", "IOSurfaceRoot");
  io_service_t platform = IOServiceGetMatchingService(0, IOServiceMatching("AppleARMPE"));
  check(platform != 0, "AppleARMPE found");
  if (platform) {
    check_model(platform);
    IOObjectRelease(platform);
  }
  io_service_t ped = IOServiceGetMatchingService(0, IOServiceMatching("IOPlatformExpertDevice"));
  check(ped != 0, "IOPlatformExpertDevice found");

  char serial[64] = {0};
  char uuid_str[64] = {0};
  uint8_t serial_data[64] = {0};
  size_t serial_data_len = 0;
  uint8_t mlb_data[64] = {0};
  size_t mlb_data_len = 0;
  if (ped) {
    check_model(ped);
    check(get_str_prop(ped, CFSTR("IOPlatformSerialNumber"), serial, sizeof serial) && strlen(serial) >= 8,
          "IOPlatformSerialNumber present");
    check(get_data_prop(ped, CFSTR("serial-number"), serial_data, sizeof serial_data, &serial_data_len),
          "serial-number data present");
    while (serial_data_len > 0 && serial_data[serial_data_len - 1] == 0) --serial_data_len;
    check(serial_data_len == strlen(serial) && memcmp(serial_data, serial, serial_data_len) == 0,
          "IOPlatformSerialNumber matches serial-number");
    check(get_data_prop(ped, CFSTR("mlb-serial-number"), mlb_data, sizeof mlb_data, &mlb_data_len) &&
              mlb_data_len >= 12,
          "mlb-serial-number present");
    check(get_str_prop(ped, CFSTR("IOPlatformUUID"), uuid_str, sizeof uuid_str) && strlen(uuid_str) == 36,
          "IOPlatformUUID present");
    IOObjectRelease(ped);
  }

  // gethostuuid() must match IOPlatformUUID byte-for-byte.
  // Resolved dynamically because the iOS SDK marks gethostuuid() macOS-only in headers.
  int (*get_host_uuid)(uint8_t[16], const struct timespec*) = dlsym(RTLD_DEFAULT, "gethostuuid");
  uint8_t host_uuid[16] = {0};
  struct timespec wait = {0, 0};
  uint8_t parsed_uuid[16] = {0};
  int uuid_ok = get_host_uuid != NULL && get_host_uuid(host_uuid, &wait) == 0 &&
                parse_uuid_str(uuid_str, parsed_uuid) && memcmp(host_uuid, parsed_uuid, 16) == 0;
  check(uuid_ok, "gethostuuid matches IOPlatformUUID");

  // Check unique-chip-id on IODeviceTree:/chosen.
  io_registry_entry_t chosen = IORegistryEntryFromPath(0, "IODeviceTree:/chosen");
  check(chosen != 0, "IODeviceTree:/chosen found");
  uint8_t dt_wifi_mac[6] = {0};
  int have_dt_wifi_mac = 0;
  if (chosen) {
    uint8_t ecid[8] = {0};
    size_t ecid_len = 0;
    int ecid_nonzero = 0;
    if (get_data_prop(chosen, CFSTR("unique-chip-id"), ecid, sizeof ecid, &ecid_len) && ecid_len == 8) {
      for (int i = 0; i < 8; ++i) ecid_nonzero |= ecid[i];
    }
    check(ecid_nonzero != 0, "unique-chip-id is non-zero 8-byte value");
    size_t mac_len = 0;
    if (get_data_prop(chosen, CFSTR("mac-address-wifi0"), dt_wifi_mac, sizeof dt_wifi_mac, &mac_len) &&
        mac_len == 6) {
      have_dt_wifi_mac = 1;
    }
    IOObjectRelease(chosen);
  }

  // en0 link-layer MAC from getifaddrs() must be valid unicast and match IOKit's en0 IOMACAddress.
  uint8_t en0_mac[6] = {0};
  int have_en0_mac = 0;
  struct ifaddrs* list = NULL;
  if (getifaddrs(&list) == 0) {
    for (struct ifaddrs* it = list; it; it = it->ifa_next) {
      if (!it->ifa_name || strcmp(it->ifa_name, "en0") != 0 || !it->ifa_addr) continue;
      if (it->ifa_addr->sa_family != AF_LINK) continue;
      const uint8_t* sdl = (const uint8_t*)it->ifa_addr;
      uint8_t nlen = sdl[5], alen = sdl[6];
      if (alen == 6 && 8 + nlen + alen <= sdl[0]) {
        memcpy(en0_mac, sdl + 8 + nlen, 6);
        have_en0_mac = 1;
        break;
      }
    }
    freeifaddrs(list);
  }
  int en0_nonzero = 0;
  for (int i = 0; i < 6; ++i) en0_nonzero |= en0_mac[i];
  check(have_en0_mac && en0_nonzero && (en0_mac[0] & 0x01) == 0, "en0 AF_LINK MAC is valid unicast");
  if (have_dt_wifi_mac) {
    check(memcmp(en0_mac, dt_wifi_mac, 6) == 0, "en0 MAC matches DeviceTree mac-address-wifi0");
  }

  io_service_t netif = IOServiceGetMatchingService(0, IOServiceMatching("IONetworkInterface"));
  if (netif) {
    uint8_t io_mac[6] = {0};
    size_t io_mac_len = 0;
    check(get_data_prop(netif, CFSTR("IOMACAddress"), io_mac, sizeof io_mac, &io_mac_len) && io_mac_len == 6 &&
              memcmp(io_mac, en0_mac, 6) == 0,
          "IONetworkInterface IOMACAddress matches en0 MAC");
    IOObjectRelease(netif);
  }

  // kern.bootsessionuuid must be a valid RFC 4122 v4 UUID shared across fork() within one boot.
  char boot_uuid[64] = {0};
  size_t blen = sizeof boot_uuid;
  uint8_t boot_bytes[16] = {0};
  int boot_ok = sysctlbyname("kern.bootsessionuuid", boot_uuid, &blen, NULL, 0) == 0 &&
                parse_uuid_str(boot_uuid, boot_bytes) && boot_uuid[14] == '4';
  check(boot_ok, "kern.bootsessionuuid is valid RFC 4122 v4");

  int pfd[2];
  if (pipe(pfd) == 0) {
    pid_t pid = fork();
    if (pid == 0) {
      close(pfd[0]);
      char child_uuid[64] = {0};
      size_t clen = sizeof child_uuid;
      if (sysctlbyname("kern.bootsessionuuid", child_uuid, &clen, NULL, 0) == 0) {
        (void)write(pfd[1], child_uuid, strlen(child_uuid));
      }
      close(pfd[1]);
      _exit(0);
    } else if (pid > 0) {
      close(pfd[1]);
      char child_uuid[64] = {0};
      ssize_t r = read(pfd[0], child_uuid, sizeof child_uuid - 1);
      close(pfd[0]);
      int st = 0;
      waitpid(pid, &st, 0);
      check(r == 36 && strcmp(child_uuid, boot_uuid) == 0,
            "kern.bootsessionuuid matches across fork");
    }
  }

  puts(bad ? "FAILED" : "done");
  return bad ? 1 : 0;
}
