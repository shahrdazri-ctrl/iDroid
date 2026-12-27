// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Diagnostic categories for --only PROGS --log services. A name, value,
// path or matching dictionary supplied by a guest must never reach the log.
#include <string_view>

#include "log.h"

namespace idroid::profile_log {

inline const char* sysctl_group(std::string_view key) {
  if (key == "hw.machine" || key == "hw.model" || key == "hw.product" ||
      key == "hw.target" || key == "hw.targettype") return "model";
  if (key == "kern.osrelease" || key == "kern.ostype" || key == "kern.osversion" ||
      key == "kern.osproductversion" || key == "kern.version") return "release";
  if (!key.starts_with("hw.")) return nullptr;
  if (key == "hw.memsize" || key == "hw.physmem" || key == "hw.usermem" ||
      key == "hw.pagesize" || key == "hw.pagesize32" || key == "hw.pagesize_compat") return "memory";
  if (key.starts_with("hw.optional.")) return "feature";
  if (key.starts_with("hw.perflevel0.")) return "cluster0";
  if (key.starts_with("hw.perflevel1.")) return "cluster1";
  if (key.starts_with("hw.perflevel") || key == "hw.nperflevels") return "cluster";
  if (key == "hw.ncpu" || key == "hw.availcpu" || key == "hw.activecpu" ||
      key.starts_with("hw.logicalcpu") || key.starts_with("hw.physicalcpu")) return "cores";
  if (key.starts_with("hw.cpufrequency") || key.starts_with("hw.busfrequency") ||
      key == "hw.tbfrequency" || key == "hw.tbfrequency_compat") return "clock";
  if (key.starts_with("hw.cpu")) return "cpu";
  if (key.find("cache") != std::string_view::npos) return "cache";
  return "other";
}

inline void sysctl(std::string_view key, int error) {
  if (auto group = sysctl_group(key))
    logf("[profile %u] sysctl %s %d", g_log_selector, group, error);
}

inline const char* registry_group(std::string_view key) {
  if (key == "model" || key == "compatible" || key == "product-name" ||
      key == "board-id" || key == "device_type") return "model";
  if (key == "IOPlatformExpertDevice" || key == "AppleARMPE" ||
      key == "IOPlatformExpert") return "platform";
  if (key == "IOEthernetInterface" || key == "IONetworkInterface" ||
      key == "IO80211Interface" || key == "IOBSDName" || key == "IOMACAddress") return "network";
  if (key == "IOMedia" || key == "IOBlockStorageDevice" ||
      key == "Size" || key == "Preferred Block Size") return "storage";
  if (key == "IOPowerSources" || key == "IOPMPowerSource" ||
      key == "AppleSmartBattery") return "power";
  if (key == "IOMobileFramebufferShim" || key == "IOFramebuffer" ||
      key == "IODisplay" || key == "display-scale") return "display";
  if (key == "IOResources") return "resources";
  if (key == "IOKitDiagnostics" || key == "IOUserServer") return "diagnostics";
  if (key == "IOHIDSystem" || key == "IOHIDResource") return "input";
  if (key == "AppleMobileFileIntegrity" || key == "AppleKeyStore" ||
      key == "AppleCredentialManager" || key == "AppleSEPManager") return "security";
  if (key == "IODTNVRAM" || key == "IONVRAM") return "options";
  if (key == "IOPMrootDomain") return "power";
  if (key == "IONetworkStack" || key == "IONetworkingFamily") return "network";
  if (key == "IOSurfaceRoot" || key == "IOCoreSurfaceRoot") return "graphics";
  if (key == "AGXAccelerator") return "agx";
  if (key == "IOAccelerator" || key == "IOGPU" || key == "IOGraphicsAccelerator2" ||
      key == "IOAcceleratorES") return "graphics";
  return "other";
}

inline const char* tree_group(std::string_view name) {
  if (name == "chosen") return "chosen";
  if (name == "product") return "model";
  if (name == "cpus") return "cpu";
  if (name == "options") return "options";
  if (name == "wlan") return "network";
  if (name == "arm-io") return "peripheral";
  return "tree";
}

inline const char* path_group(std::string_view path) {
  if (path.starts_with("IOPower:")) return "power";
  if (path.starts_with("IOService:")) {
    path.remove_prefix(sizeof("IOService:") - 1);
    if (path.empty() || path == "/") return "root";
    if (!path.starts_with('/')) return "relative";
    auto first = path.substr(0, path.find('/', 1));
    if (first == "/IOResources") {
      path.remove_prefix(first.size());
      if (path.empty() || path == "/") return "resources";
      const auto child = path.substr(1, path.find('/', 1) - 1);
      const char* group = registry_group(child);
      return std::string_view(group) == "other" ? "resource-child" : group;
    }
    if (first == "/AppleARMPE" || first == "/IOPlatformExpertDevice" ||
        first == "/device-tree" || first == "/D27AP") return "platform";
    return "service";
  }
  if (!path.starts_with("IODeviceTree:")) return "other";
  path.remove_prefix(sizeof("IODeviceTree:") - 1);
  if (path.empty() || path == "/") return "root";
  if (!path.starts_with('/')) return "relative";
  return tree_group(path.substr(1, path.find('/', 1) - 1));
}

inline void registry(const char* operation, std::string_view key, bool present) {
  std::string_view op(operation);
  auto group = op == "path" || op == "copy-from" || op == "copy-to" ? path_group(key) : registry_group(key);
  logf("[profile %u] %s %s %u", g_log_selector, operation, group, present ? 1u : 0u);
}

// Identify where the query started, including for misses. The entry's
// name, class and the property name all come from untrusted sources.
inline const char* entry_group(std::string_view name, std::string_view cls, bool tree) {
  if (!tree) return registry_group(cls);
  if (name == "device-tree") return "root";
  return tree_group(name);
}

inline void property(std::string_view key, bool present, std::string_view name,
                     std::string_view cls, bool tree, bool bytes = false) {
  logf("[profile %u] %s %s %u on %s", g_log_selector, bytes ? "bytes" : "property",
       registry_group(key), present ? 1u : 0u, entry_group(name, cls, tree));
}

}  // namespace idroid::profile_log
