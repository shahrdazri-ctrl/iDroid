// SPDX-License-Identifier: GPL-3.0-or-later
// Compiled only for the disposable iPhone session in Test. The Android package
// builds idroid-installd.m directly and has no observer or test launch command.
#define main(...) installerMain(__VA_ARGS__)
#include "../../guest/installer/idroid-installd.m"
#undef main

// Exercise the real SpringBoard launch paths. Never record identifiers, text,
// URLs or images from the screen. Only the known targets get a code.
static void observeSession(void) {
  NSString *status = @"/private/var/idroid/session-front";
  const char *launch = "/private/var/idroid/session-probe";
  NSString *last = nil;
  for (;;) {
    @autoreleasepool {
      if (access(kHomeReady, F_OK) == 0) {
        BOOL developer = unlink("/private/var/idroid/session-dev") == 0;
        if (developer || unlink(launch) == 0) {
          dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          NSString *probe = developer ? @"dev.idroid.tests.developer" : @"dev.idroid.tests.launch";
          char registration = registeredApp(ws, probe);
          BOOL requested = registration == '+' && [ws respondsToSelector:@selector(openApplicationWithBundleID:)] &&
                           [ws openApplicationWithBundleID:probe];
          NSString *result = developer ? @"/private/var/idroid/session-dev-launch" : @"/private/var/idroid/session-launch";
          [[NSString stringWithFormat:@"%c%c", registration, requested ? '+' : '-']
              writeToFile:result atomically:YES encoding:NSUTF8StringEncoding error:nil];
        }
        NSString *app = frontmostApplication();
        NSString *code = [app isEqual:@"com.apple.Preferences"] ? @"P" :
                         [app isEqual:kAppleStoreApp] ? @"I" :
                         [app isEqual:@"com.apple.mobilesafari"] ? @"U" :
                         [app isEqual:@"dev.idroid.tests.developer"] ? @"D" :
                         [app isEqual:@"dev.idroid.tests.launch"] ? @"L" : @"-";
        if (![last isEqual:code] && [code writeToFile:status atomically:YES encoding:NSUTF8StringEncoding error:nil])
          last = code;
      }
    }
    sleep(1);
  }
}

int main(int argc, char **argv) {
  if (argc == 1) {
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{ observeSession(); });
  }
  return installerMain(argc, argv);
}
