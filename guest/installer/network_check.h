// SPDX-License-Identifier: GPL-3.0-or-later

#import <Foundation/Foundation.h>
#include "network_addresses.h"
#import "apple_path.h"
#import "hardware_check.h"

// A fixed destination. Even a server redirect must not trigger a second request.
@interface IDroidNetworkCheck : NSObject <NSURLSessionDataDelegate>
@property(nonatomic, copy) void (^headers)(NSURLSessionTask *, NSURLResponse *, NSError *);
@end
@implementation IDroidNetworkCheck
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task
    willPerformHTTPRedirection:(NSHTTPURLResponse *)response newRequest:(NSURLRequest *)request
    completionHandler:(void (^)(NSURLRequest *))completionHandler {
  if (self.headers) self.headers(task, response, nil);
  completionHandler(nil);
}
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task
    didReceiveResponse:(NSURLResponse *)response
    completionHandler:(void (^)(NSURLSessionResponseDisposition))completionHandler {
  if (self.headers) {
    self.headers(task, response, nil);
    completionHandler(NSURLSessionResponseCancel);
  } else {
    completionHandler(NSURLSessionResponseAllow);
  }
}
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)error {
  // DNS, TLS and transport errors can complete a task before there are headers.
  if (self.headers) self.headers(task, task.response, error);
}
@end

// Same interfaces as tests/guest/network.c and dnslookup.c, without reporting any addresses.
static BOOL guestInterfaceUp(void) {
  struct ifaddrs *list = NULL;
  if (getifaddrs(&list)) return NO;
  BOOL up = NO;
  for (struct ifaddrs *i = list; i; i = i->ifa_next) {
    if (i->ifa_name && !strcmp(i->ifa_name, "en0") && (i->ifa_flags & IFF_UP) && i->ifa_addr &&
        diagnosticAddress(i->ifa_addr, i->ifa_addr->sa_len)) {
      up = YES;
      break;
    }
  }
  freeifaddrs(list);
  return up;
}

static char httpsResult(NSURLResponse *response, NSError *error) {
  if ([error.domain isEqual:NSURLErrorDomain]) {
    if (error.code == NSURLErrorTimedOut) return 'T';
    if (error.code <= NSURLErrorSecureConnectionFailed && error.code >= NSURLErrorClientCertificateRequired)
      return 'S';
  }
  if (error || ![response isKindOfClass:NSHTTPURLResponse.class]) return '-';
  NSInteger status = ((NSHTTPURLResponse *)response).statusCode;
  return status >= 200 && status < 300 ? '+' : 'H';
}

static NSURLSession *diagnosticSessionWithDelegate(IDroidNetworkCheck *delegate) {
  NSURLSessionConfiguration *config = NSURLSessionConfiguration.ephemeralSessionConfiguration;
  config.HTTPCookieStorage = nil;
  config.HTTPShouldSetCookies = NO;
  config.URLCredentialStorage = nil;
  config.URLCache = nil;
  config.timeoutIntervalForRequest = 8;
  config.timeoutIntervalForResource = 10;
  return [NSURLSession sessionWithConfiguration:config delegate:delegate delegateQueue:nil];
}

static NSURLSession *diagnosticSession(void) {
  return diagnosticSessionWithDelegate([IDroidNetworkCheck new]);
}

static NSURLRequest *diagnosticRequest(NSString *address) {
  NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:[NSURL URLWithString:address]];
  // account.apple.com responds to HEAD with 405. Request its public page and
  // stop as soon as the response headers arrive. Never evaluate page content.
  req.HTTPMethod = [address isEqual:@"https://account.apple.com/"] ? @"GET" : @"HEAD";
  [req setValue:@"iDroid" forHTTPHeaderField:@"User-Agent"];
  [req setValue:@"*" forHTTPHeaderField:@"Accept-Language"];
  return req;
}

static char appleResult(NSURLResponse *response, NSError *error) {
  if ([error.domain isEqual:NSURLErrorDomain]) {
    if (error.code == NSURLErrorCannotFindHost || error.code == NSURLErrorDNSLookupFailed) return 'D';
    if (error.code == NSURLErrorNotConnectedToInternet) return 'N';
  }
  char code = httpsResult(response, error);
  if (code == 'H') {
    NSInteger status = ((NSHTTPURLResponse *)response).statusCode;
    if (status >= 300 && status < 400) return 'R';
  }
  return code;
}

// A redirect from the store's home page proves little about catalog access.
// Test one public listing from Apple's lookup API. Never use an invitation,
// account, device identifier or storefront derived from the user.
enum { kCatalogMax = 65536 };
static BOOL testFlightListing(NSData *data) {
  if (!data.length || data.length > kCatalogMax) return NO;
  id json = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  id items = [json isKindOfClass:NSDictionary.class] ? json[@"results"] : nil;
  id item = [items isKindOfClass:NSArray.class] && [items count] == 1 ? items[0] : nil;
  return [item isKindOfClass:NSDictionary.class] && [item[@"trackId"] isEqual:@899247664] &&
         [item[@"bundleId"] isEqual:kTestFlightApp];
}

@interface IDroidCatalogCheck : IDroidNetworkCheck
@property(nonatomic, strong) NSMutableData *data;
@property(nonatomic) BOOL tooLarge;
@property(nonatomic, copy) void (^completion)(char);
@end
@implementation IDroidCatalogCheck
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task
    didReceiveResponse:(NSURLResponse *)response
    completionHandler:(void (^)(NSURLSessionResponseDisposition))completionHandler {
  self.tooLarge = response.expectedContentLength > kCatalogMax;
  self.data = [NSMutableData data];
  completionHandler(self.tooLarge ? NSURLSessionResponseCancel : NSURLSessionResponseAllow);
}
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task didReceiveData:(NSData *)data {
  if (self.tooLarge) return;
  if (data.length > kCatalogMax - self.data.length) {
    self.tooLarge = YES;
    [task cancel];
    return;
  }
  [self.data appendData:data];
}
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)error {
  char status = self.tooLarge ? '-' : appleResult(task.response, error);
  if (status == '+' && !testFlightListing(self.data)) status = '-';
  self.data = nil;
  if (self.completion) self.completion(status);
  self.completion = nil;
}
@end

static void checkCatalog(void (^done)(char)) {
  IDroidCatalogCheck *delegate = [IDroidCatalogCheck new];
  delegate.completion = done;
  NSURLSession *session = diagnosticSessionWithDelegate(delegate);
  NSURL *url = [NSURL URLWithString:@"https://itunes.apple.com/lookup?entity=software&id=899247664&country=us"];
  [[session dataTaskWithURL:url] resume];
  [session finishTasksAndInvalidate];
}

// Keep the report consistent with fwprep's launchd decision and AppCryptex.present.
// Public mach-o/{loader,fat}.h layouts on little-endian iOS.
static BOOL agentHeaderPresent(const uint32_t h[8], int64_t size) {
  if (size < 40) return NO;
  if (h[0] == 0xbebafeca || h[0] == 0xbfbafeca) {
    uint32_t count = __builtin_bswap32(h[1]);
    return count && count <= (size - 8) / (h[0] == 0xbebafeca ? 20 : 32);
  }
  return h[0] == 0xfeedfacf && h[1] == 0x0100000c && h[3] == 2 &&
         h[4] && h[4] <= h[5] / 8 && h[5] <= size - 32;
}

static BOOL hasSignInAgent(void) {
  int fd = open("/System/Cryptexes/App/usr/libexec/AuthenticationServicesAgent",
                O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return NO;
  struct stat agent;
  uint32_t header[8];
  BOOL present = !fstat(fd, &agent) && S_ISREG(agent.st_mode) &&
                 read(fd, header, sizeof header) == sizeof header && agentHeaderPresent(header, agent.st_size);
  close(fd);
  return present;
}

// One explicitly requested connectivity check. No account APIs, app downloads,
// user-supplied URLs, cookies, credentials, persistent cache or redirects.
// K retains V and its original set of destinations. Y also checks the four
// sign-in TLS endpoints. Only Z includes the store content hosts and
// local profile checks, after the panel lists them and the user opts in.
static void checkAppleServices(int fd, char command, void (^finish)(char)) {
  BOOL store = command == 'Z';
  BOOL signInTLS = command == 'Y' || store;
  dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY);
  LSApplicationWorkspace *ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  char local[] = {'I', 'X', 'A', 'C', hasSignInAgent() ? '+' : '-', registeredApp(ws, kAppleStoreApp),
                  registeredApp(ws, kTestFlightApp)};
  size_t offset = signInTLS ? 0 : 3;
  if (store) local[3] = 'S';
  if (!signInTLS) local[3] = 'V';
  size_t count = sizeof local - offset;
  if (write(fd, local + offset, count) != (ssize_t)count) { finish('-'); return; }

  NSArray<NSString *> *sites = @[@"https://account.apple.com/", @"https://apps.apple.com/",
                                @"https://testflight.apple.com/", @"https://www.icloud.com/"];
  NSURLSession *session = diagnosticSession();
  dispatch_queue_t queue = dispatch_queue_create("dev.idroid.service-check", DISPATCH_QUEUE_SERIAL);
  // Header requests (4), TestFlight metadata (1), reachability (7),
  // account TLS (4), store TLS (4), profile (2).
  __block struct { char codes[22]; } result = {{0}};
  NSUInteger length = store ? 22 : signInTLS ? 16 : 12;
  __block NSUInteger remaining = sites.count + 2 + (signInTLS ? 1 : 0) + (store ? 2 : 0);
  void (^publish)(void) = ^{
    remaining = 0;
    for (NSUInteger i = 0; i < length; i++)
      if (!result.codes[i]) result.codes[i] = i < 5 || (i >= 12 && i < 20) ? 'T' : '?';
    write(fd, result.codes, length - 1);
    finish(result.codes[length - 1]);
  };
  if (signInTLS) {
    checkSecureTransport(accountHosts(), queue, ^(NSData *codes) {
      if (!remaining) return;
      if (codes.length == 4) memcpy(result.codes + 12, codes.bytes, 4);
      if (--remaining == 0) publish();
    });
  }
  if (store) {
    checkSecureTransport(storeContentHosts(), queue, ^(NSData *codes) {
      if (!remaining) return;
      if (codes.length == 4) memcpy(result.codes + 16, codes.bytes, 4);
      if (--remaining == 0) publish();
    });
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
      @autoreleasepool {
        struct { char codes[2]; } hardware;
        checkHardwareProfile(hardware.codes);
        dispatch_async(queue, ^{
          if (!remaining) return;
          memcpy(result.codes + 20, hardware.codes, 2);
          if (--remaining == 0) publish();
        });
      }
    });
  }
  // Keep reachability and the listing independent of the four header
  // requests. A hung configd or resolver never holds the installer FIFO.
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    @autoreleasepool {
      NSString *path = checkApplePath();
      dispatch_async(queue, ^{
        if (!remaining) return;
        if (path.length == 7) memcpy(result.codes + 5, path.UTF8String, 7);
        if (--remaining == 0) publish();
      });
    }
  });
  checkCatalog(^(char status) {
    dispatch_async(queue, ^{
      if (!remaining || result.codes[4]) return;
      result.codes[4] = status;
      if (--remaining == 0) publish();
    });
  });
  IDroidNetworkCheck *delegate = (IDroidNetworkCheck *)session.delegate;
  delegate.headers = ^(NSURLSessionTask *task, NSURLResponse *response, NSError *error) {
    NSUInteger i = [sites indexOfObject:task.originalRequest.URL.absoluteString];
    if (i == NSNotFound) return;
    char code = appleResult(response, error);
    dispatch_async(queue, ^{
      // Cancellation after headers and redirects can produce multiple callbacks.
      if (!remaining || result.codes[i]) return;
      result.codes[i] = code;
      if (--remaining == 0) publish();
    });
  };
  for (NSString *site in sites)
    [[session dataTaskWithRequest:diagnosticRequest(site)] resume];
  [session finishTasksAndInvalidate];
  // Even a stalled resolver must eventually release the single-check slot.
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 12 * NSEC_PER_SEC), queue, ^{
    if (remaining) publish();
  });
}

// getaddrinfo can wait on mDNSResponder indefinitely. Bound the caller's
// wait independently of the libc call. Only one outstanding lookup may
// outlive a check. Its block never holds a report fd or the shared slot
// that the Apple service checks need.
static char diagnosticLookup(dispatch_time_t deadline, BOOL (^lookup)(void)) {
  static dispatch_once_t once;
  static dispatch_semaphore_t available;
  dispatch_once(&once, ^{ available = dispatch_semaphore_create(1); });
  if (dispatch_semaphore_wait(available, DISPATCH_TIME_NOW)) return 'T';
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  __block char code = 'T';
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    @autoreleasepool {
      code = lookup() ? '+' : 'D';
      dispatch_semaphore_signal(available);
      dispatch_semaphore_signal(done);
    }
  });
  // The semaphore synchronizes the result. Never read it on timeout.
  return dispatch_semaphore_wait(done, deadline) ? 'T' : code;
}

static BOOL resolvesName(const char *name) {
  struct addrinfo hints = {.ai_family = AF_UNSPEC, .ai_socktype = SOCK_STREAM}, *answer = NULL;
  int err = getaddrinfo(name, NULL, &hints, &answer);
  BOOL found = !err && diagnosticAnswer(answer);
  if (answer) freeaddrinfo(answer);
  return found;
}

// 每次检查只打开一次结果文件。即使 Android 超时后重试，迟到的写入也只会落到旧文件。
static void checkNetwork(char command) {
  int fd = open("/dev/idroid-network-report", O_WRONLY | O_CLOEXEC);
  if (fd < 0) return;
  static dispatch_semaphore_t idle;
  static dispatch_once_t once;
  dispatch_once(&once, ^{ idle = dispatch_semaphore_create(1); });
  if (dispatch_semaphore_wait(idle, DISPATCH_TIME_NOW)) {
    write(fd, "B", 1);
    close(fd);
    return;
  }
  void (^finish)(char) = ^(char code) {
    write(fd, &code, 1);
    close(fd);
    dispatch_semaphore_signal(idle);
  };
  // Do not block the control FIFO or the IPA installer on the guest resolver.
  dispatch_time_t deadline = dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC);
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    @autoreleasepool {
      if (command != 'D') { checkAppleServices(fd, command, finish); return; }
      write(fd, guestInterfaceUp() ? "+" : "-", 1);
      char dns = diagnosticLookup(deadline, ^BOOL{ return resolvesName("example.com."); });
      if (dns == 'T') { finish(dns); return; }
      // URLSession can resolve through Network.framework even when libc fails.
      // 'D' keeps HTTPS pending. Older helpers ended the report with '-' instead.
      write(fd, &dns, 1);
      NSURLSession *session = diagnosticSession();
      NSURLRequest *req = diagnosticRequest(@"https://example.com/");
      [[session dataTaskWithRequest:req completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
        finish(httpsResult(response, error));
      }] resume];
      [session finishTasksAndInvalidate];
    }
  });
}
