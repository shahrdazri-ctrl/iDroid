// SPDX-License-Identifier: GPL-3.0-or-later
// Compiled only for the disposable iPhone session in Test. The Android package
// builds idroid-installd.m directly and has no observer or test launch command.
#define main(...) installerMain(__VA_ARGS__)
#include "../../guest/installer/idroid-installd.m"
#undef main

// Read back the network service from a second client. Like idroid-dns.c,
// use the SystemConfiguration entry points on iOS. No store writes or
// network identifiers here, only presence of the four expected arrays.
extern CFTypeRef sessionStore(CFAllocatorRef, CFStringRef, void *, void *) __asm__("_SCDynamicStoreCreate");
extern CFPropertyListRef sessionValue(CFTypeRef, CFStringRef) __asm__("_SCDynamicStoreCopyValue");

static void checkPublishedService(void) {
  CFTypeRef store = sessionStore(NULL, CFSTR("iDroid service test"), NULL, NULL);
  if (!store) return;
  NSArray<NSString *> *keys = @[@"Service/dev.idroid.en0/IPv4", @"Service/dev.idroid.en0/IPv6",
                                @"Service/dev.idroid.en0/DNS", @"Global/DNS"];
  char results[4] = {0};
  for (NSUInteger i = 0; i < keys.count; ++i) {
    NSString *key = [@"State:/Network/" stringByAppendingString:keys[i]];
    id dict = CFBridgingRelease(sessionValue(store, (__bridge CFStringRef)key));
    id entries = [dict isKindOfClass:NSDictionary.class] ? dict[i < 2 ? @"Addresses" : @"ServerAddresses"] : nil;
    results[i] = [entries isKindOfClass:NSArray.class] && [entries count] ? '+' : '-';
  }
  CFRelease(store);
  [[NSData dataWithBytes:results length:sizeof results]
      writeToFile:@"/private/var/idroid/session-service" atomically:YES];
}

// libinfo and Network.framework use different paths. A successful
// NSURLSession request alone cannot prove that the system resolver is
// usable. Query the same four public names, without an HTTP request.
static void checkSystemResolver(void) {
  const char *names[] = {"account.apple.com", "apps.apple.com", "gsa.apple.com", "testflight.apple.com"};
  char codes[4];
  for (unsigned i = 0; i < sizeof codes; ++i) {
    const char *name = names[i];
    codes[i] = diagnosticLookup(dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC),
                                ^BOOL{ return resolvesName(name); });
  }
  [[NSData dataWithBytes:codes length:sizeof codes]
      writeToFile:@"/private/var/idroid/session-resolver" atomically:YES];
}

// Exercise the real SpringBoard launch paths. Never record identifiers, text,
// URLs or images from the screen. Only the known targets get a code.
static void observeSession(void) {
  NSString *status = @"/private/var/idroid/session-front";
  const char *launch = "/private/var/idroid/session-probe";
  NSString *last = nil;
  for (;;) {
    @autoreleasepool {
      if (access(kHomeReady, F_OK) == 0) {
        static dispatch_once_t once;
        dispatch_once(&once, ^{
          // Allow the first configd retry to complete after Home appears.
          dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 12 * NSEC_PER_SEC),
                         dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            @autoreleasepool {
              checkPublishedService();
              checkSystemResolver();
            }
          });
        });
        // Observe TestFlight registration only after a free-install test
        // has requested it. Never perform the installation in the helper.
        if (access("/private/var/idroid/session-check-testflight", F_OK) == 0) {
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          if (registeredApp(ws, kTestFlightApp) == '+') {
            [@"+" writeToFile:@"/private/var/idroid/session-testflight-registered" atomically:YES
                     encoding:NSUTF8StringEncoding error:nil];
            unlink("/private/var/idroid/session-check-testflight");
          }
        }
        BOOL camera = unlink("/private/var/idroid/session-camera") == 0;
        BOOL files = !camera && unlink("/private/var/idroid/session-files") == 0;
        BOOL developer = !camera && !files && unlink("/private/var/idroid/session-dev") == 0;
        BOOL capture = !camera && !files && !developer && unlink("/private/var/idroid/session-capture-app") == 0;
        if (camera || files || developer || capture || unlink(launch) == 0) {
          dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          NSString *probe = camera ? @"com.apple.camera" : files ? @"com.apple.DocumentsApp" :
                            capture ? @"dev.idroid.tests.camera" :
                            developer ? @"dev.idroid.tests.developer" : @"dev.idroid.tests.launch";
          char registration = registeredApp(ws, probe);
          BOOL requested = registration == '+' && [ws respondsToSelector:@selector(openApplicationWithBundleID:)] &&
                           [ws openApplicationWithBundleID:probe];
          NSString *result = camera ? @"/private/var/idroid/session-camera-launch" :
                             files ? @"/private/var/idroid/session-files-launch" :
                             capture ? @"/private/var/idroid/session-capture-app-launch" :
                             developer ? @"/private/var/idroid/session-dev-launch" : @"/private/var/idroid/session-launch";
          [[NSString stringWithFormat:@"%c%c", registration, requested ? '+' : '-']
              writeToFile:result atomically:YES encoding:NSUTF8StringEncoding error:nil];
        }
        NSString *app = frontmostApplication();
        NSString *code = [app isEqual:@"com.apple.Preferences"] ? @"P" :
                         [app isEqual:kAppleStoreApp] ? @"I" :
                         [app isEqual:kTestFlightApp] ? @"T" :
                         [app isEqual:@"com.apple.mobilesafari"] ? @"U" :
                         [app isEqual:@"com.apple.DocumentsApp"] ? @"F" :
                         [app isEqual:@"com.apple.camera"] ? @"C" :
                         [app isEqual:@"dev.idroid.tests.camera"] ? @"Q" :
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
