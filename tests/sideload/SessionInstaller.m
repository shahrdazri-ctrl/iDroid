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

// Apple lists these four TCP 443 destinations for account authentication
// in support.apple.com/101555. Check the guest's normal name resolution,
// certificate validation and connection setup. Send no application bytes.
// State transitions, timeouts and writes all run on the same serial queue.
static void accountTransport(void) {
  NSArray<NSString *> *hosts = @[@"account.apple.com", @"appleid.cdn-apple.com",
                                 @"idmsa.apple.com", @"gsa.apple.com"];
  dispatch_queue_t queue = dispatch_queue_create("dev.idroid.session.tls", DISPATCH_QUEUE_SERIAL);
  __block struct { char status[4]; } checks = {{0}};
  __block NSUInteger remaining = hosts.count;
  for (NSUInteger i = 0; i < hosts.count; i++) {
    nw_endpoint_t endpoint = nw_endpoint_create_host(hosts[i].UTF8String, "443");
    nw_parameters_t params = nw_parameters_create_secure_tcp(NW_PARAMETERS_DEFAULT_CONFIGURATION,
                                                             NW_PARAMETERS_DEFAULT_CONFIGURATION);
    nw_connection_t connection = nw_connection_create(endpoint, params);
    void (^done)(char) = ^(char result) {
      if (checks.status[i]) return;
      checks.status[i] = result;
      if (--remaining == 0) {
        NSData *flags = [NSData dataWithBytes:checks.status length:sizeof checks.status];
        [flags writeToFile:@"/private/var/idroid/session-transport" atomically:YES];
      }
    };
    if (!connection) {
      dispatch_async(queue, ^{ done('-'); });
      continue;
    }
    nw_connection_set_queue(connection, queue);
    nw_connection_set_state_changed_handler(connection, ^(nw_connection_state_t state, nw_error_t error) {
      if (state == nw_connection_state_ready) {
        done('+');
      } else if (state == nw_connection_state_failed) {
        nw_error_domain_t domain = error ? nw_error_get_error_domain(error) : nw_error_domain_invalid;
        done(domain == nw_error_domain_dns ? 'D' : domain == nw_error_domain_tls ? 'S' : '-');
      } else {
        return;
      }
      nw_connection_cancel(connection);
    });
    nw_connection_start(connection);
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 12 * NSEC_PER_SEC), queue, ^{
      if (!checks.status[i]) {
        done('T');
        nw_connection_cancel(connection);
      }
    });
  }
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
          accountTransport();
          // Allow the first configd retry to complete after Home appears.
          dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 12 * NSEC_PER_SEC),
                         dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{ checkPublishedService(); });
        });
        BOOL camera = unlink("/private/var/idroid/session-camera") == 0;
        BOOL files = !camera && unlink("/private/var/idroid/session-files") == 0;
        BOOL developer = !camera && !files && unlink("/private/var/idroid/session-dev") == 0;
        if (camera || files || developer || unlink(launch) == 0) {
          dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
          LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
          NSString *probe = camera ? @"com.apple.camera" : files ? @"com.apple.DocumentsApp" :
                            developer ? @"dev.idroid.tests.developer" : @"dev.idroid.tests.launch";
          char registration = registeredApp(ws, probe);
          BOOL requested = registration == '+' && [ws respondsToSelector:@selector(openApplicationWithBundleID:)] &&
                           [ws openApplicationWithBundleID:probe];
          NSString *result = camera ? @"/private/var/idroid/session-camera-launch" :
                             files ? @"/private/var/idroid/session-files-launch" :
                             developer ? @"/private/var/idroid/session-dev-launch" : @"/private/var/idroid/session-launch";
          [[NSString stringWithFormat:@"%c%c", registration, requested ? '+' : '-']
              writeToFile:result atomically:YES encoding:NSUTF8StringEncoding error:nil];
        }
        NSString *app = frontmostApplication();
        NSString *code = [app isEqual:@"com.apple.Preferences"] ? @"P" :
                         [app isEqual:kAppleStoreApp] ? @"I" :
                         [app isEqual:@"com.apple.mobilesafari"] ? @"U" :
                         [app isEqual:@"com.apple.DocumentsApp"] ? @"F" :
                         [app isEqual:@"com.apple.camera"] ? @"C" :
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
