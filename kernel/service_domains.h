// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Fixed groups shared by the disposable DNS-SD check and the optional
// TCP diagnostic. No request name is returned or saved.
#include <string.h>
#include <strings.h>

static inline char idroidDnsGroup(const char *name) {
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
