// SPDX-License-Identifier: GPL-3.0-or-later
// Compiled only for the disposable iPhone session in Test. The Android package
// builds idroid-installd.m directly and has no observer or test launch command.
#define main(...) installerMain(__VA_ARGS__)
#include "../../guest/installer/idroid-installd.m"
#undef main
#import <Network/Network.h>
#import <SystemConfiguration/SystemConfiguration.h>

// An HTTPS success can coexist with the offline status an iOS client checks
// first. Ask both generations of the public reachability APIs on a full boot.
static char reachability(SCNetworkReachabilityRef target) {
  if (!target) return '?';
  SCNetworkReachabilityFlags flags = 0;
  BOOL valid = SCNetworkReachabilityGetFlags(target, &flags);
  CFRelease(target);
  if (!valid) return '?';
  if (!(flags & kSCNetworkReachabilityFlagsReachable)) return '-';
  return (flags & kSCNetworkReachabilityFlagsConnectionRequired) ? 'C' : '+';
}

static void checkPath(void) {
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  nw_path_monitor_t monitor = nw_path_monitor_create();
  __block NSString *path = nil;
  if (monitor) {
    nw_path_monitor_set_queue(monitor, dispatch_queue_create("dev.idroid.test-path", DISPATCH_QUEUE_SERIAL));
    nw_path_monitor_set_update_handler(monitor, ^(nw_path_t state) {
      if (path) return;
      path = [NSString stringWithFormat:@"%c%c%c%c",
              nw_path_get_status(state) == nw_path_status_satisfied ? '+' : '-',
              nw_path_has_ipv4(state) ? '+' : '-', nw_path_has_ipv6(state) ? '+' : '-',
              nw_path_has_dns(state) ? '+' : '-'];
      dispatch_semaphore_signal(done);
    });
    nw_path_monitor_start(monitor);
  }
  BOOL ready = monitor && !dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC));
  if (monitor) nw_path_monitor_cancel(monitor);
  struct sockaddr_in dest = {.sin_family = AF_INET, .sin_len = sizeof dest};
  char route = reachability(SCNetworkReachabilityCreateWithAddress(NULL, (const struct sockaddr *)&dest));
  char account = reachability(SCNetworkReachabilityCreateWithName(NULL, "account.apple.com"));
  char store = reachability(SCNetworkReachabilityCreateWithName(NULL, "apps.apple.com"));
  NSString *codes = [NSString stringWithFormat:@"%@%c%c%c", ready ? path : @"????", route, account, store];
  [codes writeToFile:@"/private/var/idroid/session-path" atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

// Public catalog metadata only, separate from any authenticated transaction.
// Use a fresh session with the same cookie, credential and redirect restrictions.
static void checkListing(void) {
  NSURLSession *session = diagnosticSession();
  NSURL *url = [NSURL URLWithString:@"https://itunes.apple.com/lookup?entity=software&id=899247664&country=us"];
  NSURLRequest *request = [NSURLRequest requestWithURL:url];
  [[session dataTaskWithRequest:request completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
    char result = appleResult(response, error);
    if (result == '+') {
      id json = data.length && data.length < 65536
                  ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
      id items = [json isKindOfClass:NSDictionary.class] ? json[@"results"] : nil;
      id item = [items isKindOfClass:NSArray.class] && [items count] == 1 ? items[0] : nil;
      if (![item isKindOfClass:NSDictionary.class] || ![item[@"trackId"] isEqual:@899247664] ||
          ![item[@"bundleId"] isEqual:kTestFlightApp]) result = '-';
    }
    [[NSString stringWithFormat:@"%c", result] writeToFile:@"/private/var/idroid/session-catalog"
                                                atomically:YES encoding:NSUTF8StringEncoding error:nil];
  }] resume];
  [session finishTasksAndInvalidate];
}

// Exercise the real SpringBoard launch paths. Never record identifiers, text,
// URLs or images from the screen. Only the known targets get a code.
static void observeSession(void) {
  NSString *status = @"/private/var/idroid/session-front";
  const char *launch = "/private/var/idroid/session-probe";
  NSString *last = nil;
  BOOL checked = NO;
  for (;;) {
    @autoreleasepool {
      if (access(kHomeReady, F_OK) == 0) {
        if (!checked) {
          checked = YES;
          dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            @autoreleasepool { checkListing(); checkPath(); }
          });
        }
        if (unlink(launch) == 0) {
          dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          NSString *probe = @"dev.idroid.tests.launch";
          char registration = registeredApp(ws, probe);
          BOOL requested = registration == '+' && [ws respondsToSelector:@selector(openApplicationWithBundleID:)] &&
                           [ws openApplicationWithBundleID:probe];
          [[NSString stringWithFormat:@"%c%c", registration, requested ? '+' : '-']
              writeToFile:@"/private/var/idroid/session-launch" atomically:YES encoding:NSUTF8StringEncoding error:nil];
        }
        NSString *app = frontmostApplication();
        NSString *code = [app isEqual:@"com.apple.Preferences"] ? @"P" :
                         [app isEqual:kAppleStoreApp] ? @"I" :
                         [app isEqual:@"com.apple.mobilesafari"] ? @"U" :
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
