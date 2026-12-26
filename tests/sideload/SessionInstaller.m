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
  // A service may have addresses and DNS without being the primary
  // service selected by configd. Record only the fixed comparisons.
  char primary[4] = {0};
  for (NSUInteger i = 0; i < 2; i++) {
    NSString *key = i ? @"State:/Network/Global/IPv6" : @"State:/Network/Global/IPv4";
    id state = CFBridgingRelease(sessionValue(store, (__bridge CFStringRef)key));
    NSDictionary *values = [state isKindOfClass:NSDictionary.class] ? state : nil;
    primary[2*i] = [values[@"PrimaryInterface"] isEqual:@"en0"] ? '+' : '-';
    primary[2*i+1] = [values[@"PrimaryService"] isEqual:@"dev.idroid.en0"] ? '+' : '-';
  }
  CFRelease(store);
  [[NSData dataWithBytes:primary length:sizeof primary]
      writeToFile:@"/private/var/idroid/session-primary" atomically:YES];
  [[NSData dataWithBytes:results length:sizeof results]
      writeToFile:@"/private/var/idroid/session-service" atomically:YES];
}

// The metadata lookup, catalog and artwork can take different routes.
// Use the public web catalog's endpoints, never a credential or HTTP
// request. This probe is compiled only for a disposable iPhone session.
static void checkStoreContent(void) {
  NSArray<NSString *> *hosts = @[@"itunes.apple.com", @"amp-api-edge.apps.apple.com",
                                 @"is1-ssl.mzstatic.com", @"apptrailers.itunes.apple.com"];
  dispatch_queue_t queue = dispatch_queue_create("dev.idroid.tests.content", DISPATCH_QUEUE_SERIAL);
  checkSecureTransport(hosts, queue, ^(NSData *states) {
    if (states.length == 4)
      [states writeToFile:@"/private/var/idroid/session-content" atomically:YES];
  });
}

// The Linux guest without a panel has a default route but no host
// transport metadata. Compare what a path subscriber actually receives.
static void checkNetworkType(void) {
  nw_path_monitor_t monitor = nw_path_monitor_create();
  if (!monitor) return;
  dispatch_queue_t queue = dispatch_queue_create("dev.idroid.tests.route", DISPATCH_QUEUE_SERIAL);
  nw_path_monitor_set_queue(monitor, queue);
  nw_path_monitor_set_update_handler(monitor, ^(nw_path_t path) {
    const char flags[] = {nw_path_get_status(path) == nw_path_status_satisfied ? '+' : '-',
                          nw_path_uses_interface_type(path, nw_interface_type_wired) ? '+' : '-',
                          nw_path_uses_interface_type(path, nw_interface_type_wifi) ? '+' : '-',
                          nw_path_uses_interface_type(path, nw_interface_type_cellular) ? '+' : '-'};
    [[NSData dataWithBytes:flags length:sizeof flags]
        writeToFile:@"/private/var/idroid/session-transport" atomically:YES];
    nw_path_monitor_cancel(monitor);
  });
  nw_path_monitor_start(monitor);
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC), queue, ^{
    nw_path_monitor_cancel(monitor);
  });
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
              checkNetworkType();
              checkStoreContent();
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
        // Compare the ordinary HTTPS launch path on a fresh iPhone with
        // store links. Only public searches, Apps and TestFlight.
        static const struct {
          const char *trigger;
          __unsafe_unretained NSString *page;
        } catalog[] = {
            {"/private/var/idroid/session-web-testflight", @"https://apps.apple.com/us/iphone/search?term=TestFlight"},
            {"/private/var/idroid/session-web-garageband", @"https://apps.apple.com/us/iphone/search?term=GarageBand"},
            {"/private/var/idroid/session-https-testflight", @"https://apps.apple.com/us/app/testflight/id899247664"},
            {"/private/var/idroid/session-https-apps", @"https://apps.apple.com/us/iphone/apps"},
        };
        for (size_t i = 0; i < sizeof catalog / sizeof catalog[0]; ++i) {
          if (unlink(catalog[i].trigger) != 0) continue;
          dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          openGuestPage(ws, catalog[i].page);
          break;
        }
        // Each trigger names one fixed, known target. No path, URL or
        // application identifier is ever taken from the marker contents.
        static const struct {
          const char *trigger;
          __unsafe_unretained NSString *bundle;
          __unsafe_unretained NSString *result;
        } targets[] = {
            {"/private/var/idroid/session-camera", @"com.apple.camera", @"/private/var/idroid/session-camera-launch"},
            {"/private/var/idroid/session-files", @"com.apple.DocumentsApp", @"/private/var/idroid/session-files-launch"},
            {"/private/var/idroid/session-dev", @"dev.idroid.tests.developer", @"/private/var/idroid/session-dev-launch"},
            {"/private/var/idroid/session-finder", @"dev.shahrdazri.s23lab.appfinder", @"/private/var/idroid/session-finder-launch"},
            {"/private/var/idroid/session-capture-app", @"dev.idroid.tests.camera", @"/private/var/idroid/session-capture-app-launch"},
            {"/private/var/idroid/session-group", @"dev.idroid.tests.groupprobe", @"/private/var/idroid/session-group-launch"},
            {"/private/var/idroid/session-isolation", @"dev.idroid.tests.isolationprobe", @"/private/var/idroid/session-isolation-launch"},
            {"/private/var/idroid/session-probe", @"dev.idroid.tests.launch", @"/private/var/idroid/session-launch"},
        };
        for (size_t i = 0; i < sizeof targets / sizeof targets[0]; ++i) {
          if (unlink(targets[i].trigger) != 0) continue;
          dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          NSString *probe = targets[i].bundle;
          char registration = registeredApp(ws, probe);
          BOOL requested = registration == '+' && [ws respondsToSelector:@selector(openApplicationWithBundleID:)] &&
                           [ws openApplicationWithBundleID:probe];
          [[NSString stringWithFormat:@"%c%c", registration, requested ? '+' : '-']
              writeToFile:targets[i].result atomically:YES encoding:NSUTF8StringEncoding error:nil];
          break;
        }
        NSString *app = frontmostApplication();
        NSString *code = [app isEqual:@"com.apple.Preferences"] ? @"P" :
                         [app isEqual:kAppleStoreApp] ? @"I" :
                         [app isEqual:kTestFlightApp] ? @"T" :
                         [app isEqual:@"com.apple.mobilesafari"] ? @"U" :
                         [app isEqual:@"com.apple.DocumentsApp"] ? @"F" :
                         [app isEqual:@"com.apple.camera"] ? @"C" :
                         [app isEqual:@"dev.idroid.tests.camera"] ? @"Q" :
                         [app isEqual:@"dev.idroid.tests.groupprobe"] ? @"B" :
                         [app isEqual:@"dev.idroid.tests.isolationprobe"] ? @"N" :
                         [app isEqual:@"dev.idroid.tests.developer"] ? @"D" :
                         [app isEqual:@"dev.shahrdazri.s23lab.appfinder"] ? @"A" :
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
