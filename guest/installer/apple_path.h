// SPDX-License-Identifier: GPL-3.0-or-later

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

static NSString *checkApplePath(void) {
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  nw_path_monitor_t monitor = nw_path_monitor_create();
  __block NSString *path = nil;
  if (monitor) {
    nw_path_monitor_set_queue(monitor, dispatch_queue_create("dev.idroid.service-path", DISPATCH_QUEUE_SERIAL));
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
  // Probe the active family. Asking for 0.0.0.0 on native IPv6 could report
  // the network unavailable even when Apple's sites work through DNS64.
  struct sockaddr_in dest = {.sin_family = AF_INET, .sin_len = sizeof dest};
  struct sockaddr_in6 dest6 = {.sin6_family = AF_INET6, .sin6_len = sizeof dest6};
  BOOL native6 = ready && [path characterAtIndex:1] == '-' && [path characterAtIndex:2] == '+';
  const struct sockaddr *address = native6 ? (const struct sockaddr *)&dest6 : (const struct sockaddr *)&dest;
  char route = reachability(SCNetworkReachabilityCreateWithAddress(NULL, address));
  char account = reachability(SCNetworkReachabilityCreateWithName(NULL, "account.apple.com"));
  char store = reachability(SCNetworkReachabilityCreateWithName(NULL, "apps.apple.com"));
  return [NSString stringWithFormat:@"%@%c%c%c", ready ? path : @"????", route, account, store];
}

// Apple lists these four TCP 443 destinations for account authentication
// in support.apple.com/101555. Check the guest's normal name resolution,
// certificate validation and connection setup. Send no application bytes.
// State transitions, timeouts and writes all run on the same serial queue.
static NSArray<NSString *> *accountHosts(void) {
  return @[@"account.apple.com", @"appleid.cdn-apple.com", @"idmsa.apple.com", @"gsa.apple.com"];
}

static NSArray<NSString *> *storeContentHosts(void) {
  return @[@"itunes.apple.com", @"amp-api-edge.apps.apple.com",
           @"is1-ssl.mzstatic.com", @"apptrailers.itunes.apple.com"];
}

static void checkSecureTransport(NSArray<NSString *> *hosts, dispatch_queue_t queue,
                                 void (^complete)(NSData *)) {
  __block struct { char status[4]; } checks = {{0}};
  if (hosts.count != sizeof checks.status) {
    dispatch_async(queue, ^{ complete(nil); });
    return;
  }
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
        complete([NSData dataWithBytes:checks.status length:sizeof checks.status]);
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
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC), queue, ^{
      if (!checks.status[i]) {
        done('T');
        nw_connection_cancel(connection);
      }
    });
  }
}
