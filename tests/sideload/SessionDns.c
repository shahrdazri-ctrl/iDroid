// SPDX-License-Identifier: GPL-3.0-or-later
// Test only. Record the caller class, destination category and address
// families returned by DNS-SD. Never write names, addresses, process IDs,
// connection data or the request itself. The APK builds idroid-dns.c directly.
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#include <unistd.h>

static char sessionDnsClient(const char *path) {
  const char *base = strrchr(path, '/');
  if (!base || !base[1]) return '?';
  ++base;
  if (!strcmp(base, "AppStore")) return 'I';
  if (!strcmp(base, "AppFinder")) return 'F';
  if (!strcmp(base, "appstored")) return 'S';
  if (!strcmp(base, "itunesstored")) return 'T';
  if (!strcmp(base, "amsaccountsd")) return 'M';
  if (!strcmp(base, "storekitd") || !strcmp(base, "StoreKitUIService") ||
      !strcmp(base, "AppStoreUIService") || !strcmp(base, "jetpackassetd")) return 'K';
  if (!strcmp(base, "idroid-installd")) return 'P';
  if (!strcmp(base, "Runner") || !strcmp(base, "DevRunner")) return 'D';
  if (!strcmp(base, "akd") || !strcmp(base, "appleaccountd") ||
      !strcmp(base, "accountsd") || !strcmp(base, "appleidsetupd")) return 'A';
  return 0;
}

static char sessionDnsService(const char *name) {
  static const struct { const char *host; char group; } destinations[] = {
    {"apps.apple.com", 'p'}, {"itunes.apple.com", 'l'}, {"testflight.apple.com", 't'},
    {"rss.marketingtools.apple.com", 'r'},
    {"account.apple.com", 'a'}, {"idmsa.apple.com", 'a'}, {"appleid.cdn-apple.com", 'a'},
    {"gsa.apple.com", 'a'}, {".apps.apple.com", 'c'}, {".itunes.apple.com", 'i'},
    {".mzstatic.com", 'm'}, {".icloud.com", 'u'}, {".cdn-apple.com", 'd'}, {".apple.com", 'o'},
  };
  size_t n = strlen(name);
  if (n && name[n - 1] == '.') --n;
  for (size_t i = 0; i < sizeof destinations / sizeof *destinations; ++i) {
    const char *host = destinations[i].host;
    size_t length = strlen(host);
    if ((host[0] == '.' ? n > length : n == length) &&
        !strncasecmp(name + n - length, host, length)) return destinations[i].group;
  }
  return 'x';
}

#ifndef SESSION_DNS_HOST_TEST
#include <dlfcn.h>
#include <xpc/xpc.h>
extern int proc_pidpath(int, void *, uint32_t);

static const char resultPath[] = "/private/var/idroid/session-dns";
static int enabled;
typedef pid_t (*PeerPID)(xpc_connection_t);
static PeerPID peerPID;

__attribute__((constructor)) static void enableSessionDns(void) {
  enabled = access(resultPath, F_OK) == 0;
  // The iPhone SDK does not declare a usable peer PID accessor for
  // applications. The disposable system service can run without it.
  // A peer name is only evidence for counts, never an authorization.
  if (enabled) peerPID = (PeerPID)dlsym(RTLD_DEFAULT, "xpc_connection_get_pid");
}

static void sessionDnsAnswer(xpc_connection_t peer, const char *host, uint32_t n4, uint32_t n6) {
  if (!enabled) return;
  int saved = errno;
  int fd = open(resultPath, O_WRONLY | O_APPEND | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
  if (fd >= 0) {
    struct stat info;
    if (fstat(fd, &info) == 0 && S_ISREG(info.st_mode) && info.st_nlink == 1 && info.st_size < 12288) {
      pid_t pid = peerPID ? peerPID(peer) : 0;
      char path[4096] = {0};
      if (pid > 0 && proc_pidpath(pid, path, sizeof path) <= 0) path[0] = 0;
      path[sizeof path - 1] = 0;
      char client = sessionDnsClient(path);
      if (client) {
        char result[3] = {client, sessionDnsService(host), n4 ? (n6 ? 'b' : '4') : n6 ? '6' : '-'};
        (void)write(fd, result, sizeof result);
      }
    }
    close(fd);
  }
  errno = saved;
}

#define IDROID_SESSION_DNS sessionDnsAnswer
#include "../../guest/dns/idroid-dns.c"
#endif
