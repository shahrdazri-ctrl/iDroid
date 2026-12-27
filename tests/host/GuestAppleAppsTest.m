// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the same launch and diagnostic code as the guest with an in-memory
// workspace. No requests are started and no Apple Account is needed.
#import <Foundation/Foundation.h>
#include <assert.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>

// Avoid colliding with any framework implementation on the Mac runner.
#define LSApplicationWorkspace IDroidTestWorkspace
@interface LSApplicationWorkspace : NSObject
@property(nonatomic) BOOL installed;
@property(nonatomic) BOOL canLaunch;
@property(nonatomic) BOOL acceptsPage;
@property(nonatomic, copy) NSString *lastBundle;
@property(nonatomic, copy) NSString *lastPage;
+ (instancetype)defaultWorkspace;
- (BOOL)openApplicationWithBundleID:(NSString *)bundle;
- (BOOL)applicationIsInstalled:(NSString *)bundle;
- (BOOL)openSensitiveURL:(NSURL *)url withOptions:(NSDictionary *)options;
@end

@implementation LSApplicationWorkspace
+ (instancetype)defaultWorkspace { return [self new]; }
- (BOOL)openApplicationWithBundleID:(NSString *)bundle {
  self.lastBundle = bundle;
  return self.canLaunch;
}
- (BOOL)applicationIsInstalled:(NSString *)bundle { return self.installed; }
- (BOOL)openSensitiveURL:(NSURL *)url withOptions:(NSDictionary *)options {
  assert(!options.count);
  self.lastPage = url.absoluteString;
  return self.acceptsPage;
}
@end

#import "../../guest/installer/apple_apps.h"
#import "../../guest/installer/network_check.h"

static void checkAgentImage(void) {
  FILE *tmp = tmpfile();
  assert(tmp);
  int fd = fileno(tmp);
  uint32_t agent[60] = {
    0xfeedfacf, 0x0100000c, 0, 2, 2, 144,
    [8] = 0x19, 72, [20] = 192, [26] = 0x19, 72, [36] = 192, 0, 48
  };
  assert(pwrite(fd, agent, sizeof agent, 0) == sizeof agent);
  assert(agentImagePresent(fd, 240) && !agentImagePresent(fd, 239));
  assert(!agentImagePresent(fd, 39) && !agentImagePresent(fd, 175));
  agent[37] = UINT32_MAX;
  assert(pwrite(fd, agent, sizeof agent, 0) == sizeof agent && !agentImagePresent(fd, 240));
  agent[37] = 0;
  agent[27] = 0;
  assert(pwrite(fd, agent, sizeof agent, 0) == sizeof agent && !agentImagePresent(fd, 240));
  agent[27] = 72;
  for (int wide = 0; wide <= 1; ++wide) {
    uint32_t fat[32 + 60] = {wide ? 0xbfbafeca : 0xbebafeca, __builtin_bswap32(2)};
    uint32_t *second = &fat[wide ? 10 : 7];
    second[wide ? 3 : 2] = __builtin_bswap32(128);
    second[wide ? 5 : 3] = __builtin_bswap32(240);
    memcpy(fat + 32, agent, sizeof agent);
    assert(pwrite(fd, fat, sizeof fat, 0) == sizeof fat && !agentImagePresent(fd, sizeof fat));
    second[0] = __builtin_bswap32(0x0100000c);
    assert(pwrite(fd, fat, sizeof fat, 0) == sizeof fat);
    assert(agentImagePresent(fd, sizeof fat) && !agentImagePresent(fd, sizeof fat - 1));
    second[wide ? 5 : 3] = __builtin_bswap32(239);
    assert(pwrite(fd, fat, sizeof fat, 0) == sizeof fat && !agentImagePresent(fd, sizeof fat));
  }
  assert(ftruncate(fd, 96) == 0 && !agentImagePresent(fd, 368));
  fclose(tmp);
}

static void networkAddresses(void) {
  struct sockaddr_in v4 = {.sin_family = AF_INET};
  struct sockaddr_in6 v6 = {.sin6_family = AF_INET6};
  struct addrinfo a = {.ai_addrlen = sizeof v4, .ai_addr = (struct sockaddr *)&v4};
  struct addrinfo aaaa = {.ai_addrlen = sizeof v6, .ai_addr = (struct sockaddr *)&v6};
  const char *bad4[] = {"0.0.0.0", "127.0.0.2", "169.254.1.1", "224.0.0.1", "255.255.255.255", NULL};
  const char *bad6[] = {"::", "::1", "::ffff:127.0.0.1", "fe80::1", "ff02::1", NULL};
  assert(!diagnosticAnswer(NULL));
  for (int i = 0; bad4[i]; i++) {
    assert(inet_pton(AF_INET, bad4[i], &v4.sin_addr) == 1);
    assert(!diagnosticAnswer(&a));
  }
  for (int i = 0; bad6[i]; i++) {
    assert(inet_pton(AF_INET6, bad6[i], &v6.sin6_addr) == 1);
    assert(!diagnosticAnswer(&aaaa));
  }
  assert(inet_pton(AF_INET6, "fd00:1234::2", &v6.sin6_addr) == 1 && diagnosticAnswer(&aaaa));
  assert(inet_pton(AF_INET6, "64:ff9b::c000:201", &v6.sin6_addr) == 1 && diagnosticAnswer(&aaaa));
  assert(!diagnosticAddress(aaaa.ai_addr, sizeof v6 - 1));
  a.ai_next = &aaaa;
  assert(diagnosticAnswer(&a));  // unusable A, then a valid synthesized AAAA
  a.ai_next = NULL;
  assert(inet_pton(AF_INET, "100.64.1.1", &v4.sin_addr) == 1 && diagnosticAnswer(&a));
  assert(!diagnosticAddress(a.ai_addr, sizeof v4 - 1));
}

static void destinations(void) {
  LSApplicationWorkspace *ws = [LSApplicationWorkspace new];
  ws.acceptsPage = ws.canLaunch = YES;
  assert(openAppleApp(ws, 'P') && [ws.lastPage isEqual:@"prefs:root=APPLE_ACCOUNT"] && !ws.lastBundle);
  ws.acceptsPage = NO;
  assert(openAppleApp(ws, 'P') && [ws.lastBundle isEqual:@"com.apple.Preferences"]);
  ws.acceptsPage = YES;
  assert(openAppleApp(ws, 'U') && [ws.lastPage isEqual:@"https://account.apple.com/account"]);
  assert(openAppleApp(ws, 'H') && [ws.lastPage isEqual:@"https://account.apple.com/"]);
  assert(openAppleApp(ws, 'O') && [ws.lastPage isEqual:@"https://www.icloud.com/"]);
  assert(openAppleApp(ws, 'M') && [ws.lastPage isEqual:@"itms-apps://apps.apple.com/account"]);
  ws.lastPage = nil;
  assert(openAppleApp(ws, 'I') && [ws.lastBundle isEqual:@"com.apple.AppStore"]);
  assert(openAppleApp(ws, 'T') && [ws.lastBundle isEqual:@"com.apple.TestFlight"] && !ws.lastPage);
  ws.installed = YES;
  ws.canLaunch = NO;
  assert(!openAppleApp(ws, 'T') && !ws.lastPage);
  ws.installed = NO;
  assert(openAppleApp(ws, 'T') && [ws.lastPage isEqual:@"itms-apps://apps.apple.com/app/id899247664"]);
  ws.lastBundle = ws.lastPage = nil;
  for (int i = 0; i < 256; ++i) {
    if (i == 'P' || i == 'U' || i == 'I' || i == 'T' || i == 'M' || i == 'H' || i == 'O') continue;
    assert(!openAppleApp(ws, (char)i) && !ws.lastBundle && !ws.lastPage);
  }
  assert(!openAppleApp(nil, 'T') && registeredApp(nil, kTestFlightApp) == '?');
}

static void links(void) {
  AppleLinkReader link = {0};
  int pages = 0, commands = 0;
  const char *chunks[] = {"I[s8992", "47664][t61314232", "63334434]P",
      "[s0][s01][s-1][s1234567890123][t613142326333442f][tABCD][t613142326333443400]",
      "[s12A][W][U][K][B][s123456789012345678901]T", NULL};
  for (int part = 0; chunks[part]; part++) {
    for (const char *c = chunks[part]; *c; ++c) {
      NSString *page = nil;
      if (!readAppleLink(&link, *c, &page)) {
        assert(commands < 3 && *c == "IPT"[commands]);
        commands++;
      } else if (page) {
        assert(pages < 2);
        assert([page isEqual:pages ? @"https://testflight.apple.com/join/a1B2c3D4"
                                  : @"itms-apps://apps.apple.com/app/id899247664"]);
        pages++;
      }
    }
  }
  assert(!link.active && pages == 2 && commands == 3);
  LSApplicationWorkspace *ws = [LSApplicationWorkspace new];
  ws.acceptsPage = YES;
  ws.installed = YES;
  assert(openAppleLink(ws, @"https://testflight.apple.com/join/a1B2c3D4") &&
         [ws.lastPage isEqual:@"itms-beta://testflight.apple.com/join/a1B2c3D4"]);
  ws.installed = NO;
  assert(openAppleLink(ws, @"https://testflight.apple.com/join/a1B2c3D4") &&
         [ws.lastPage isEqual:@"https://testflight.apple.com/join/a1B2c3D4"]);
  assert(openAppleLink(ws, @"itms-apps://apps.apple.com/app/id408709785") &&
         [ws.lastPage isEqual:@"itms-apps://apps.apple.com/app/id408709785"]);
}

static void lookupDeadline(void) {
  dispatch_time_t deadline = dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC);
  assert(diagnosticLookup(deadline, ^BOOL{ return YES; }) == '+');
  assert(diagnosticLookup(deadline, ^BOOL{ return NO; }) == 'D');
  dispatch_semaphore_t resume = dispatch_semaphore_create(0);
  dispatch_semaphore_t late = dispatch_semaphore_create(0);
  assert(diagnosticLookup(DISPATCH_TIME_NOW, ^BOOL{
    assert(!dispatch_semaphore_wait(resume, deadline));
    dispatch_semaphore_signal(late);
    return YES;
  }) == 'T');
  // Retry while the timed-out call is blocked. Avoid accumulating a
  // thread for each retry and never apply the late reply to a new test.
  assert(diagnosticLookup(deadline, ^BOOL{ abort(); }) == 'T');
  dispatch_semaphore_signal(resume);
  assert(!dispatch_semaphore_wait(late, deadline));
  for (int attempt = 0; attempt < 100; ++attempt) {
    char code = diagnosticLookup(deadline, ^BOOL{ return NO; });
    if (code == 'D') return;
    assert(code == 'T');
    usleep(10000);
  }
  abort();
}

static void checks(void) {
  NSArray *expected = @[@"account.apple.com", @"appleid.cdn-apple.com", @"idmsa.apple.com", @"gsa.apple.com"];
  assert([accountHosts() isEqualToArray:expected]);
  NSArray *store = @[@"itunes.apple.com", @"amp-api-edge.apps.apple.com",
                     @"is1-ssl.mzstatic.com", @"apptrailers.itunes.apple.com"];
  assert([storeContentHosts() isEqualToArray:store]);
  const char board[] = "Board";
  const char list[] = "Board\0Phone\0";
  CFDataRef profile = CFDataCreate(NULL, (const UInt8 *)list, sizeof list);
  assert(profilePropertyMatches(profile, board, sizeof board));
  assert(!profilePropertyMatches(profile, "Boar", sizeof "Boar"));
  assert(!profilePropertyMatches(profile, "Phone", sizeof "Phone"));
  assert(!profilePropertyMatches(profile, list, sizeof list));
  assert(!profilePropertyMatches(profile, board, 0));
  assert(!profilePropertyMatches(CFSTR("Board"), board, sizeof board));
  assert(!profilePropertyMatches(NULL, board, sizeof board));
  CFRelease(profile);
  profile = CFDataCreate(NULL, (const UInt8 *)board, sizeof board - 1);
  assert(profilePropertyMatches(profile, board, sizeof board));
  assert(!profilePropertyMatches(profile, board, sizeof board - 1));
  CFRelease(profile);
  checkAgentImage();
  NSURLSession *session = diagnosticSession();
  NSURLSessionConfiguration *config = session.configuration;
  assert(!config.HTTPShouldSetCookies && !config.HTTPCookieStorage && !config.URLCredentialStorage);
  assert(!config.URLCache && config.timeoutIntervalForResource <= 10);
  [session invalidateAndCancel];
  NSURLRequest *req = diagnosticRequest(@"https://example.org/");
  assert([req.HTTPMethod isEqual:@"HEAD"] && !req.HTTPBody && !req.HTTPBodyStream);
  assert(![req valueForHTTPHeaderField:@"Cookie"] && ![req valueForHTTPHeaderField:@"Authorization"]);
  NSURLRequest *account = diagnosticRequest(@"https://account.apple.com/");
  assert([account.HTTPMethod isEqual:@"GET"] && !account.HTTPBody && !account.HTTPBodyStream);
  assert(![account valueForHTTPHeaderField:@"Cookie"] && ![account valueForHTTPHeaderField:@"Authorization"]);
  assert([diagnosticRequest(@"https://account.apple.com.example.org/").HTTPMethod isEqual:@"HEAD"]);
  IDroidNetworkCheck *delegate = [IDroidNetworkCheck new];
  __block BOOL headers = NO, cancelled = NO;
  NSHTTPURLResponse *page = [[NSHTTPURLResponse alloc] initWithURL:account.URL statusCode:200
                                                      HTTPVersion:nil headerFields:nil];
  delegate.headers = ^(NSURLSessionTask *task, NSURLResponse *response, NSError *error) {
    headers = response == page && !error;
  };
  [delegate URLSession:nil dataTask:nil didReceiveResponse:page
      completionHandler:^(NSURLSessionResponseDisposition d) { cancelled = d == NSURLSessionResponseCancel; }];
  assert(headers && cancelled);
  __block BOOL stopped = NO;
  [[IDroidNetworkCheck new] URLSession:nil task:nil willPerformHTTPRedirection:nil newRequest:req
                    completionHandler:^(NSURLRequest *redirect) { stopped = !redirect; }];
  assert(stopped);
  NSData *listed = [@"{\"results\":[{\"trackId\":899247664,\"bundleId\":\"com.apple.TestFlight\"}]}"
                    dataUsingEncoding:NSUTF8StringEncoding];
  assert(testFlightListing(listed));
  for (NSString *invalid in @[@"", @"null", @"{\"results\":[]}", @"{\"results\":[false]}",
                               @"{\"results\":[{\"trackId\":42,\"bundleId\":\"com.apple.TestFlight\"}]}",
                               @"{\"results\":[{\"trackId\":899247664,\"bundleId\":\"another.app\"}]}"])
    assert(!testFlightListing([invalid dataUsingEncoding:NSUTF8StringEncoding]));
  IDroidCatalogCheck *catalog = [IDroidCatalogCheck new];
  catalog.data = [NSMutableData data];
  [catalog URLSession:nil dataTask:nil didReceiveData:listed];
  assert(testFlightListing(catalog.data) && !catalog.tooLarge);
  [catalog URLSession:nil dataTask:nil didReceiveData:[NSMutableData dataWithLength:kCatalogMax]];
  assert(catalog.tooLarge && catalog.data.length == listed.length);
  __block char result = 0;
  catalog.completion = ^(char c) { result = c; };
  [catalog URLSession:nil task:nil didCompleteWithError:nil];
  assert(result == '-' && !catalog.data && !catalog.completion);
  for (NSArray *pair in @[@[@204, @"+"], @[@302, @"R"], @[@404, @"H"], @[@503, @"H"]]) {
    NSHTTPURLResponse *r = [[NSHTTPURLResponse alloc] initWithURL:req.URL statusCode:[pair[0] integerValue]
                                                    HTTPVersion:nil headerFields:nil];
    assert(appleResult(r, nil) == [pair[1] characterAtIndex:0]);
  }
  for (NSArray *pair in @[@[@(NSURLErrorCannotFindHost), @"D"], @[@(NSURLErrorDNSLookupFailed), @"D"],
                         @[@(NSURLErrorNotConnectedToInternet), @"N"], @[@(NSURLErrorTimedOut), @"T"],
                         @[@(NSURLErrorServerCertificateUntrusted), @"S"], @[@(NSURLErrorCancelled), @"-"]]) {
    NSError *e = [NSError errorWithDomain:NSURLErrorDomain code:[pair[0] integerValue] userInfo:nil];
    assert(appleResult(nil, e) == [pair[1] characterAtIndex:0]);
  }
}

int main(void) {
  @autoreleasepool {
    networkAddresses();
    destinations();
    links();
    lookupDeadline();
    checks();
    puts("Guest Apple app destinations and service checks passed");
  }
  return 0;
}
