// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the same launch and diagnostic code as the guest with an in-memory
// workspace. No requests are started and no Apple Account is needed.
#import <Foundation/Foundation.h>
#include <assert.h>
#include <dlfcn.h>
#include <fcntl.h>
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

static void destinations(void) {
  LSApplicationWorkspace *ws = [LSApplicationWorkspace new];
  ws.acceptsPage = ws.canLaunch = YES;
  assert(openAppleApp(ws, 'P') && [ws.lastPage isEqual:@"prefs:root=APPLE_ACCOUNT"] && !ws.lastBundle);
  ws.acceptsPage = NO;
  assert(openAppleApp(ws, 'P') && [ws.lastBundle isEqual:@"com.apple.Preferences"]);
  ws.acceptsPage = YES;
  assert(openAppleApp(ws, 'U') && [ws.lastPage isEqual:@"https://account.apple.com/account"]);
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
    if (i == 'P' || i == 'U' || i == 'I' || i == 'T') continue;
    assert(!openAppleApp(ws, (char)i) && !ws.lastBundle && !ws.lastPage);
  }
  assert(!openAppleApp(nil, 'T') && registeredApp(nil, kTestFlightApp) == '?');
}

static void checks(void) {
  NSURLSession *session = diagnosticSession();
  NSURLSessionConfiguration *config = session.configuration;
  assert(!config.HTTPShouldSetCookies && !config.HTTPCookieStorage && !config.URLCredentialStorage);
  assert(!config.URLCache && config.timeoutIntervalForResource <= 10);
  [session invalidateAndCancel];
  NSURLRequest *req = diagnosticRequest(@"https://example.org/");
  assert([req.HTTPMethod isEqual:@"HEAD"] && !req.HTTPBody && !req.HTTPBodyStream);
  assert(![req valueForHTTPHeaderField:@"Cookie"] && ![req valueForHTTPHeaderField:@"Authorization"]);
  __block BOOL stopped = NO;
  [[IDroidNetworkCheck new] URLSession:nil task:nil willPerformHTTPRedirection:nil newRequest:req
                    completionHandler:^(NSURLRequest *redirect) { stopped = !redirect; }];
  assert(stopped);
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
    destinations();
    checks();
    puts("Guest Apple app destinations and service checks passed");
  }
  return 0;
}
