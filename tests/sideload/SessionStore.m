// SPDX-License-Identifier: GPL-3.0-or-later
// Only linked into the manual, disposable iPhone workflow. The portable
// LaunchProbe fixture stays fully local. No login, receipt or payment request.
#import <Security/Security.h>
#import <StoreKit/StoreKit.h>
#import <UIKit/UIKit.h>

// Confine this to a single test item in the probe's default access group.
// Local Keychain access is independent of an iCloud or App Store session.
static NSString *checkMarker(void) {
  NSDictionary *key = @{(__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
                        (__bridge id)kSecAttrService: @"dev.idroid.tests.launch.local",
                        (__bridge id)kSecAttrAccount: @"session-probe"};
  NSData *value = [@"LaunchProbe marker" dataUsingEncoding:NSUTF8StringEncoding];
  NSMutableDictionary *add = [key mutableCopy];
  add[(__bridge id)kSecAttrAccessible] = (__bridge id)kSecAttrAccessibleWhenUnlockedThisDeviceOnly;
  add[(__bridge id)kSecValueData] = value;
  OSStatus result = SecItemAdd((__bridge CFDictionaryRef)add, NULL);
  if (result != errSecSuccess) return [NSString stringWithFormat:@"add %d", (int)result];
  NSMutableDictionary *read = [key mutableCopy];
  read[(__bridge id)kSecReturnData] = @YES;
  read[(__bridge id)kSecMatchLimit] = (__bridge id)kSecMatchLimitOne;
  CFTypeRef found = NULL;
  result = SecItemCopyMatching((__bridge CFDictionaryRef)read, &found);
  id marker = CFBridgingRelease(found);
  OSStatus removed = SecItemDelete((__bridge CFDictionaryRef)key);
  if (result != errSecSuccess) return [NSString stringWithFormat:@"read %d", (int)result];
  if (removed != errSecSuccess) return [NSString stringWithFormat:@"delete %d", (int)removed];
  return [value isEqual:marker] ? @"ok" : @"different";
}

static void writeResult(NSDictionary *record) {
  NSURL *dir = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
  NSData *data = [NSJSONSerialization dataWithJSONObject:record options:0 error:nil];
  [data writeToURL:[dir URLByAppendingPathComponent:@"StoreProbe.json"] atomically:YES];
}

static NSString *errorCategory(NSError *error) {
  if (!error) return @"unavailable";
  for (NSString *domain in @[SKErrorDomain, NSURLErrorDomain, NSPOSIXErrorDomain, NSOSStatusErrorDomain,
                             @"ASDErrorDomain", @"AMSErrorDomain", @"AKAuthenticationError"]) {
    if ([error.domain isEqual:domain]) return [NSString stringWithFormat:@"%@ %ld", domain, (long)error.code];
  }
  return @"other";
}

void sessionStoreCheck(UIViewController *presenter) {
  // Do not block UIKit on securityd. Write each result independently to
  // distinguish a stalled service from a failure in another one.
  static SKStoreProductViewController *product, *garage;
  NSMutableDictionary *record = [@{@"local": @"waiting", @"product": @"waiting", @"storefront": @"waiting",
                                   @"garage": @"waiting"}
                                 mutableCopy];
  writeResult(record);
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    @autoreleasepool {
      NSString *local = checkMarker();
      dispatch_async(dispatch_get_main_queue(), ^{
        record[@"local"] = local;
        writeResult(record);
      });
    }
  });
  // Only availability, never a region, account or any other personal data.
  record[@"storefront"] = [SKPaymentQueue defaultQueue].storefront ? @"available" : @"unavailable";
  writeResult(record);
  // Ask StoreKit to load GarageBand independently of the shared App Store
  // link. A successful completion does not imply a download or launch.
  garage = [SKStoreProductViewController new];
  [garage loadProductWithParameters:@{SKStoreProductParameterITunesItemIdentifier: @408709785}
                     completionBlock:^(BOOL loaded, NSError *error) {
    dispatch_async(dispatch_get_main_queue(), ^{
      record[@"garage"] = loaded ? @"loaded" : errorCategory(error);
      writeResult(record);
      garage = nil;
    });
  }];
  product = [SKStoreProductViewController new];
  [product loadProductWithParameters:@{SKStoreProductParameterITunesItemIdentifier: @899247664}
                     completionBlock:^(BOOL loaded, NSError *error) {
    dispatch_async(dispatch_get_main_queue(), ^{
      record[@"product"] = loaded ? @"loaded" : errorCategory(error);
      writeResult(record);
      if (loaded && presenter.view.window && !presenter.presentedViewController) {
        [presenter presentViewController:product animated:NO completion:^{
          record[@"presented"] = @YES;
          writeResult(record);
        }];
      }
    });
  }];
}
