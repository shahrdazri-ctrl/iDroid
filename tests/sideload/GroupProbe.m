// SPDX-License-Identifier: GPL-3.0-or-later
#import <UIKit/UIKit.h>

// Only this fixture's non-secret marker. The share extension never examines
// the content supplied by a host app.
static NSString *checkGroup(void) {
  NSString *group = @"group.dev.idroid.tests.sharedprobe";
  NSURL *root = [NSFileManager.defaultManager containerURLForSecurityApplicationGroupIdentifier:group];
#ifdef ISOLATION_PROBE
  return root ? @"Unexpected test group access" : @"Group unavailable as expected";
#else
  if (!root) return @"GROUP_UNAVAILABLE";
  NSUserDefaults *shared = [[NSUserDefaults alloc] initWithSuiteName:group];
  if (!shared) return @"SUITE_UNAVAILABLE";
  NSURL *file = [root URLByAppendingPathComponent:@"probe.txt"];
  NSError *error = nil;
  NSString *disk = [NSString stringWithContentsOfURL:file encoding:NSUTF8StringEncoding error:&error];
  NSString *saved = [shared stringForKey:@"groupProbeMarker"];
#ifdef SHARE_PROBE
  if (!disk) return [NSString stringWithFormat:@"FILE_READ %ld", (long)error.code];
  if (!saved.length) return @"PREFERENCE_MISSING";
  if (![saved isEqualToString:disk]) return @"PREFERENCE_MISMATCH";
  return [@"Extension read " stringByAppendingString:disk];
#else
  NSUserDefaults *local = NSUserDefaults.standardUserDefaults;
  NSString *previous = [local stringForKey:@"lastMarker"];
  if (previous && (![previous isEqualToString:disk] || ![previous isEqualToString:saved])) {
#ifdef IDROID_SESSION_TEST
    if (!disk) return @"GROUP_FILE_MISSING";
    if (!saved) return @"GROUP_PREFERENCE_MISSING";
    if ([disk isEqualToString:saved]) return @"PRIVATE_PREFERENCE_MISMATCH";
    if ([disk isEqualToString:previous]) return @"GROUP_PREFERENCE_MISMATCH";
    if ([saved isEqualToString:previous]) return @"GROUP_FILE_MISMATCH";
#endif
    return @"PERSISTENCE_MISMATCH";
  }
  if (!previous && (disk || saved)) return @"PRIVATE_MARKER_MISSING";
  if (!disk && !(error && [error.domain isEqualToString:NSCocoaErrorDomain] &&
                 error.code == NSFileReadNoSuchFileError)) return @"FILE_READ_FAILED";
  NSInteger run = [local integerForKey:@"runs"] + 1;
  NSString *build = [NSBundle.mainBundle objectForInfoDictionaryKey:@"CFBundleVersion"];
  NSString *marker = [NSString stringWithFormat:@"Build %@ · Run %ld", build, (long)run];
  if (![marker writeToURL:file atomically:YES encoding:NSUTF8StringEncoding error:&error])
    return [NSString stringWithFormat:@"FILE_WRITE %ld", (long)error.code];
  [shared setObject:marker forKey:@"groupProbeMarker"];
  [local setObject:marker forKey:@"lastMarker"];
  [local setInteger:run forKey:@"runs"];
  return marker;
#endif
#endif
}

@interface GroupController : UIViewController
@end
@implementation GroupController
- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemBackgroundColor;
  UILabel *label = [UILabel new];
  label.numberOfLines = 0;
  label.textAlignment = NSTextAlignmentCenter;
  label.text = checkGroup();
#if defined(IDROID_SESSION_TEST) && !defined(SHARE_PROBE)
  // Only a fixed outcome in this test app's own Documents. The negative
  // control never reads the shared file, even on unexpected access.
#ifdef ISOLATION_PROBE
  NSString *name = @"IsolationProbe-result";
  NSString *result = [label.text isEqual:@"Group unavailable as expected"] ? @"+" : @"-";
#else
  NSString *name = @"GroupProbe-result";
  NSDictionary *trials = @{@"Build 1 · Run 1": @"1", @"Build 1 · Run 2": @"2", @"Build 2 · Run 3": @"3",
      @"GROUP_UNAVAILABLE": @"G", @"SUITE_UNAVAILABLE": @"S", @"PERSISTENCE_MISMATCH": @"P",
      @"GROUP_FILE_MISSING": @"F", @"GROUP_PREFERENCE_MISSING": @"H", @"PRIVATE_PREFERENCE_MISMATCH": @"L",
      @"GROUP_PREFERENCE_MISMATCH": @"U", @"GROUP_FILE_MISMATCH": @"D",
      @"PRIVATE_MARKER_MISSING": @"M", @"FILE_READ_FAILED": @"R"};
  NSString *result = trials[label.text] ?: @"-";
#endif
  NSURL *docs = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
  [result writeToURL:[docs URLByAppendingPathComponent:name] atomically:YES encoding:NSUTF8StringEncoding error:nil];
#endif
  UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:@[label]];
  stack.axis = UILayoutConstraintAxisVertical;
  stack.spacing = 20;
#ifdef SHARE_PROBE
  UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
  [button setTitle:@"Done" forState:UIControlStateNormal];
  [button addTarget:self action:@selector(done) forControlEvents:UIControlEventTouchUpInside];
  [stack addArrangedSubview:button];
#endif
  stack.translatesAutoresizingMaskIntoConstraints = NO;
  [self.view addSubview:stack];
  [NSLayoutConstraint activateConstraints:@[
    [stack.centerYAnchor constraintEqualToAnchor:self.view.centerYAnchor],
    [stack.leadingAnchor constraintEqualToAnchor:self.view.leadingAnchor constant:16],
    [stack.trailingAnchor constraintEqualToAnchor:self.view.trailingAnchor constant:-16]
  ]];
}
#ifdef SHARE_PROBE
- (void)done {
  [self.extensionContext completeRequestReturningItems:@[] completionHandler:nil];
}
#endif
@end

#ifndef SHARE_PROBE
@interface ProbeScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end
@implementation ProbeScene
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
  self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
  self.window.rootViewController = [GroupController new];
  [self.window makeKeyAndVisible];
}
@end

@interface ProbeApp : UIResponder <UIApplicationDelegate>
@end
@implementation ProbeApp
@end

int main(int argc, char **argv) {
  @autoreleasepool { return UIApplicationMain(argc, argv, nil, NSStringFromClass(ProbeApp.class)); }
}
#endif
