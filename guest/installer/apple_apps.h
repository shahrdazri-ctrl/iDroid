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

static BOOL openAppleApp(LSApplicationWorkspace *ws, char command) {
  BOOL canOpen = [ws respondsToSelector:@selector(openApplicationWithBundleID:)];
  switch (command) {
    case 'P':
      return openGuestPage(ws, @"prefs:root=APPLE_ACCOUNT") ||
             (canOpen && [ws openApplicationWithBundleID:@"com.apple.Preferences"]);
    case 'U':
      return openGuestPage(ws, @"https://account.apple.com/account");
    case 'I':
      return canOpen && [ws openApplicationWithBundleID:kAppleStoreApp];
    case 'T':
      if (canOpen && [ws openApplicationWithBundleID:kTestFlightApp]) return YES;
      // Do not suggest reinstalling a registered app that just failed to open.
      if (registeredApp(ws, kTestFlightApp) == '+') return NO;
      return openGuestPage(ws, @"itms-apps://apps.apple.com/app/id899247664");
    default:
      return NO;
  }
}
