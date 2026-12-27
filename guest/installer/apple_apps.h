// SPDX-License-Identifier: GPL-3.0-or-later

// Only these destinations can be opened from the panel. All account entry,
// invitations, authorization and installs stay in the iOS applications.
static NSString *const kAppleStoreApp = @"com.apple.AppStore";
static NSString *const kTestFlightApp = @"com.apple.TestFlight";

static char registeredApp(LSApplicationWorkspace *ws, NSString *bundle) {
  if (![ws respondsToSelector:@selector(applicationIsInstalled:)]) return '?';
  return [ws applicationIsInstalled:bundle] ? '+' : '-';
}

static BOOL openGuestPage(LSApplicationWorkspace *ws, NSString *page) {
  return [ws respondsToSelector:@selector(openSensitiveURL:withOptions:)] &&
         [ws openSensitiveURL:[NSURL URLWithString:page] withOptions:@{}];
}

static BOOL openAppleLink(LSApplicationWorkspace *ws, NSString *page) {
  NSString *const prefix = @"https://testflight.apple.com/join/";
  if ([page hasPrefix:prefix] && registeredApp(ws, kTestFlightApp) == '+') {
    NSString *direct = [@"itms-beta://testflight.apple.com/join/"
        stringByAppendingString:[page substringFromIndex:prefix.length]];
    if (openGuestPage(ws, direct)) return YES;
  }
  return openGuestPage(ws, page);
}

static BOOL openAppleApp(LSApplicationWorkspace *ws, char command) {
  BOOL canOpen = [ws respondsToSelector:@selector(openApplicationWithBundleID:)];
  switch (command) {
    case 'P':
      return openGuestPage(ws, @"prefs:root=APPLE_ACCOUNT") ||
             (canOpen && [ws openApplicationWithBundleID:@"com.apple.Preferences"]);
    case 'U':
      return openGuestPage(ws, @"https://account.apple.com/account");
    case 'H':
      return openGuestPage(ws, @"https://account.apple.com/");
    case 'O':
      return openGuestPage(ws, @"https://www.icloud.com/");
    case 'I':
      return canOpen && [ws openApplicationWithBundleID:kAppleStoreApp];
    case 'M':
      return openGuestPage(ws, @"itms-apps://apps.apple.com/account");
    case 'T':
      if (canOpen && [ws openApplicationWithBundleID:kTestFlightApp]) return YES;
      // Do not suggest reinstalling a registered app that just failed to open.
      if (registeredApp(ws, kTestFlightApp) == '+') return NO;
      return openGuestPage(ws, @"itms-apps://apps.apple.com/app/id899247664");
    default:
      return NO;
  }
}

// The Android side sends only "[s<digits>]" or "[t<16 lowercase hex digits>]".
// Reconstruct a fixed Apple destination here. Neither endpoint accepts an
// arbitrary URL, and splitting/coalescing FIFO reads cannot change an action.
typedef struct {
  char data[17];
  unsigned used;
  BOOL active;
} AppleLinkReader;

static int appleLinkHex(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  return -1;
}

static NSString *appleLinkDestination(const AppleLinkReader *link) {
  if (link->used < 2 || link->used > sizeof link->data) return nil;
  if (link->data[0] == 's' && link->used <= 13 && link->data[1] != '0') {
    for (unsigned i = 1; i < link->used; i++)
      if (link->data[i] < '0' || link->data[i] > '9') return nil;
    return [NSString stringWithFormat:@"itms-apps://apps.apple.com/app/id%.*s",
                                      (int)link->used - 1, link->data + 1];
  }
  if (link->data[0] != 't' || link->used != 17) return nil;
  char code[9] = {0};
  for (unsigned i = 0; i < 8; i++) {
    int hi = appleLinkHex(link->data[1 + 2*i]), lo = appleLinkHex(link->data[2 + 2*i]);
    if (hi < 0 || lo < 0) return nil;
    int c = 16 * hi + lo;
    if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return nil;
    code[i] = (char)c;
  }
  return [NSString stringWithFormat:@"https://testflight.apple.com/join/%s", code];
}

// Return NO only for a regular one-byte quick action. Consume an entire
// invalid frame without interpreting any of its bytes as actions.
static BOOL readAppleLink(AppleLinkReader *link, char c, NSString **destination) {
  *destination = nil;
  if (!link->active) {
    if (c != '[') return NO;
    link->active = YES;
  } else if (c == ']') {
    *destination = appleLinkDestination(link);
    *link = (AppleLinkReader){0};
  } else if (link->used < sizeof link->data) {
    link->data[link->used++] = c;
  } else {
    link->used = sizeof link->data + 1;
  }
  return YES;
}
