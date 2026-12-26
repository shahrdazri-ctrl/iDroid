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
