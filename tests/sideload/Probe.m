// SPDX-License-Identifier: GPL-3.0-or-later
#import <UIKit/UIKit.h>

extern int probeBuild(void);
#ifdef IDROID_SESSION_TEST
extern void sessionStoreCheck(UIViewController *presenter);
extern void sessionAudioCheck(NSUInteger number);
#endif

@interface Probe : UIViewController
@property(nonatomic, strong) UIButton *button;
@property(nonatomic, strong) NSURL *record;
@property(nonatomic, strong) NSMutableArray *runs;
@property(nonatomic, strong) NSMutableDictionary *run;
@property(nonatomic) NSTimeInterval started;
#ifdef IDROID_SESSION_TEST
- (void)sessionActive:(BOOL)active;
#endif
- (void)update;
@end

@implementation Probe
- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemBackgroundColor;
  self.button = [UIButton buttonWithType:UIButtonTypeSystem];
  self.button.frame = self.view.bounds;
  self.button.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  self.button.titleLabel.numberOfLines = 0;
  self.button.titleLabel.textAlignment = NSTextAlignmentCenter;
  [self.button addTarget:self action:@selector(tap) forControlEvents:UIControlEventTouchUpInside];
  [self.view addSubview:self.button];
  NSURL *docs = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
  self.record = [docs URLByAppendingPathComponent:@"LaunchTrials.json"];
  NSData *data = [NSData dataWithContentsOfURL:self.record];
  self.runs = data ? [NSJSONSerialization JSONObjectWithData:data options:NSJSONReadingMutableContainers error:nil]
                   : [NSMutableArray array];
  self.run = [@{@"build":@(probeBuild()), @"taps":@0, @"seconds":@0} mutableCopy];
  [self.runs addObject:self.run];
  [self.button setTitle:@"Tap to verify the first screen" forState:UIControlStateNormal];
}

- (void)viewDidAppear:(BOOL)animated {
  [super viewDidAppear:animated];
  if (self.started) return;
  self.started = NSProcessInfo.processInfo.systemUptime;
#ifdef IDROID_SESSION_TEST
  [self sessionActive:self.view.window.windowScene.activationState == UISceneActivationStateForegroundActive];
#else
  [self update];
#endif
  [self performSelector:@selector(update) withObject:nil afterDelay:31];
}

#ifdef IDROID_SESSION_TEST
// A rendered frame and viewDidAppear can precede scene activation.
// Also revoke the marker if another scene comes to the front.
- (void)sessionActive:(BOOL)active {
  if (!self.started) return;
  self.run[@"interactive"] = @(active);
  [self update];
}
#endif

- (void)tap {
  self.run[@"taps"] = @([self.run[@"taps"] integerValue] + 1);
  if (NSProcessInfo.processInfo.systemUptime - self.started >= 30) self.run[@"lateTap"] = @YES;
  [self update];
#ifdef IDROID_SESSION_TEST
  if (self.runs.count <= 3 && [self.run[@"taps"] integerValue] == 1) sessionAudioCheck(self.runs.count);
  if (self.runs.count == 1) {
    // No more input on this launch. A product view must never receive a tap.
    if ([self.run[@"taps"] integerValue] == 2 && [self.run[@"lateTap"] boolValue]) sessionStoreCheck(self);
  }
#endif
}

- (void)update {
  self.run[@"seconds"] = @((NSInteger)(NSProcessInfo.processInfo.systemUptime - self.started));
  NSData *data = [NSJSONSerialization dataWithJSONObject:self.runs options:0 error:nil];
  BOOL saved = [data writeToURL:self.record atomically:YES];
#ifdef IDROID_SESSION_TEST
  // viewDidAppear and the marker file can precede the first composed
  // frame. Give each input phase a distinct full-screen button colour.
  // No later screen, including the product sheet, is a tap target.
  NSInteger taps = [self.run[@"taps"] integerValue];
  switch (taps) {
    case 0:
      self.button.backgroundColor = [UIColor colorWithRed:0.18 green:0.12 blue:0.56 alpha:1];
      break;
    case 1:
      self.button.backgroundColor = [UIColor colorWithRed:0.08 green:0.44 blue:0.33 alpha:1];
      break;
    default:
      self.button.backgroundColor = UIColor.systemBackgroundColor;
      break;
  }
  [self.button setTitleColor:(taps < 2 ? UIColor.whiteColor : UIColor.labelColor)
                    forState:UIControlStateNormal];
#endif
  NSString *status = [NSString stringWithFormat:@"Build %@ · Run %lu\n%@ taps · %@ seconds\n%@",
      self.run[@"build"], (unsigned long)self.runs.count, self.run[@"taps"], self.run[@"seconds"],
      saved ? ([self.run[@"lateTap"] boolValue] ? @"Late tap recorded" : @"Tap after 30 seconds") : @"Storage failed"];
  [self.button setTitle:status forState:UIControlStateNormal];
}
@end

@interface ProbeScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end
@implementation ProbeScene
#ifdef IDROID_SESSION_TEST
- (void)sceneDidBecomeActive:(UIScene *)scene {
  [(Probe *)self.window.rootViewController sessionActive:YES];
}
- (void)sceneWillResignActive:(UIScene *)scene {
  [(Probe *)self.window.rootViewController sessionActive:NO];
}
#endif
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
  self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
  self.window.rootViewController = [Probe new];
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
