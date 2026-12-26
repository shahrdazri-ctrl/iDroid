// SPDX-License-Identifier: GPL-3.0-or-later
#import <UIKit/UIKit.h>
#import <AVFoundation/AVFoundation.h>
#import "CameraColor.h"

#if IDROID_SESSION_TEST
// Only the disposable guest build reports flags and known numeric codes.
// Never publish media, device identifiers, error descriptions or paths.
static NSString *stagePath(NSString *name) {
  NSString *file = [@"Documents/CameraProbe-" stringByAppendingString:name];
  return [NSHomeDirectory() stringByAppendingPathComponent:file];
}
static void cameraResult(NSString *stage, BOOL value) {
  [(value ? @"+" : @"-") writeToFile:stagePath(stage) atomically:YES encoding:NSUTF8StringEncoding error:nil];
}
// Never export localized descriptions, userInfo, paths or unknown domains.
static void cameraIssue(NSString *stage, NSError *error) {
  if (![error isKindOfClass:NSError.class]) return;
  NSString *kind = [error.domain isEqual:AVFoundationErrorDomain] ? @"av" :
                   [error.domain isEqual:NSOSStatusErrorDomain] ? @"os" :
                   [error.domain isEqual:NSPOSIXErrorDomain] ? @"posix" : nil;
  NSString *value = kind && error.code >= INT32_MIN && error.code <= INT32_MAX ?
        [NSString stringWithFormat:@"%@ %ld", kind, (long)error.code] : @"other";
  [value writeToFile:stagePath(stage) atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

// Require actual image decoding and the two alternating test colours.
// Accept either orientation of the synthetic chart. Report one bit only.
static BOOL matchesStill(NSData *data) {
  UIImage *image = data.length ? [UIImage imageWithData:data] : nil;
  CGImageRef pixels = image.CGImage;
  if (!pixels) return NO;
  size_t w = CGImageGetWidth(pixels), h = CGImageGetHeight(pixels);
  if (MAX(w, h) != 1920 || MIN(w, h) != 1080) return NO;
  uint8_t samples[8 * 8 * 4] = {0};
  CGColorSpaceRef color = CGColorSpaceCreateDeviceRGB();
  if (!color) return NO;
  CGContextRef context = CGBitmapContextCreate(samples, 8, 8, 8, 32, color,
      kCGBitmapByteOrder32Big | kCGImageAlphaPremultipliedLast);
  CGColorSpaceRelease(color);
  if (!context) return NO;
  CGContextDrawImage(context, CGRectMake(0, 0, 8, 8), pixels);
  CGContextRelease(context);
  int first = 0;
  for (int i = 0; i < 4; ++i) {
    const uint8_t *p = samples + 4 * ((2 + 4 * (i / 2)) * 8 + 2 + 4 * (i % 2));
    int tile = p[1] > MAX(p[0], p[2]) + 30 ? 1 : p[1] + 30 < MIN(p[0], p[2]) ? -1 : 0;
    if (!i) first = tile;
    if (!tile || tile != ((i == 1 || i == 2) ? -first : first)) return NO;
  }
  return YES;
}
#else
#define cameraResult(stage, value) ((void)0)
#endif

// Compare an ordinary AVCaptureVideoPreviewLayer with a video-data consumer.
// Only aggregate diagnostics leave the sample callback.
// No pictures are stored or sent over the network.
static NSString *brightnessRange(CVPixelBufferRef pixel) {
  OSType format = CVPixelBufferGetPixelFormatType(pixel);
  BOOL bgra = format == kCVPixelFormatType_32BGRA;
  if (!bgra && format != kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange &&
      format != kCVPixelFormatType_420YpCbCr8BiPlanarFullRange) return @"Unknown format";
  if (!bgra && !CVPixelBufferGetPlaneCount(pixel)) return @"Missing luma";
  if (CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly)) return @"Unreadable";
  const uint8_t *base = bgra ? CVPixelBufferGetBaseAddress(pixel) : CVPixelBufferGetBaseAddressOfPlane(pixel, 0);
  size_t stride = bgra ? CVPixelBufferGetBytesPerRow(pixel) : CVPixelBufferGetBytesPerRowOfPlane(pixel, 0);
  size_t w = CVPixelBufferGetWidth(pixel), h = CVPixelBufferGetHeight(pixel);
  int low = 255, high = 0;
  if (base && stride >= w * (bgra ? 4 : 1)) {
    for (size_t y = 0; y < h; y += MAX(1, h / 12)) {
      for (size_t x = 0; x < w; x += MAX(1, w / 16)) {
        const uint8_t *p = base + y * stride + x * (bgra ? 4 : 1);
        int value = bgra ? (29*p[0] + 150*p[1] + 77*p[2]) / 256 : p[0];
        low = MIN(low, value);
        high = MAX(high, value);
      }
    }
  }
  CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);
  return low <= high ? [NSString stringWithFormat:@"Brightness %d–%d", low, high] : @"Unreadable";
}

// Never cache a pre-authorization miss. Probe optional lenses separately so
// their absence cannot suppress a real wide-angle device.
static NSArray *lensTypes(void) {
  return @[AVCaptureDeviceTypeBuiltInWideAngleCamera, AVCaptureDeviceTypeBuiltInUltraWideCamera,
           AVCaptureDeviceTypeBuiltInTelephotoCamera];
}

static NSString *discover(void) {
  NSMutableString *summary = [NSMutableString string];
  for (NSNumber *side in @[@(AVCaptureDevicePositionBack), @(AVCaptureDevicePositionFront)]) {
    [summary appendString:side.integerValue == AVCaptureDevicePositionBack ? @"B" : @" F"];
    for (AVCaptureDeviceType type in lensTypes()) {
      AVCaptureDeviceDiscoverySession *scan = [AVCaptureDeviceDiscoverySession
          discoverySessionWithDeviceTypes:@[type] mediaType:AVMediaTypeVideo position:side.integerValue];
      [summary appendString:scan.devices.count ? @"+" : @"–"];
    }
  }
  return summary;
}

@interface ProbeSamples : NSObject <AVCaptureVideoDataOutputSampleBufferDelegate>
@property(nonatomic,copy) void (^report)(NSUInteger, NSString *);
@property(nonatomic) NSUInteger received, accepted, invalid, failures;
@property(nonatomic) CMTime last, kept;
@property(nonatomic) double reported;
#if IDROID_SESSION_TEST
@property(nonatomic) BOOL dataOnly;
@property(nonatomic) BOOL fullHD;
#endif
@end

@implementation ProbeSamples
- (void)captureOutput:(AVCaptureOutput *)output didOutputSampleBuffer:(CMSampleBufferRef)sample
       fromConnection:(AVCaptureConnection *)connection {
  CVPixelBufferRef pixel = CMSampleBufferGetImageBuffer(sample);
  CMTime pts = CMSampleBufferGetPresentationTimeStamp(sample);
  self.received++;
  if (!CMTIME_IS_NUMERIC(pts) || (CMTIME_IS_VALID(self.last) && CMTimeCompare(pts,self.last)<=0)) {
    self.invalid++;
  } else {
    self.last = pts;
    if (!CMTIME_IS_VALID(self.kept) || CMTimeCompare(CMTimeSubtract(pts,self.kept),CMTimeMake(1,24))>=0) {
      self.kept = pts;
      self.accepted++;
      CIImage *image = pixel ? [CIImage imageWithCVPixelBuffer:pixel] : nil;
      if (!image || image.extent.size.width!=CVPixelBufferGetWidth(pixel) ||
          image.extent.size.height!=CVPixelBufferGetHeight(pixel)) self.failures++;
    }
  }
#if IDROID_SESSION_TEST
  if (self.fullHD && (!pixel || CVPixelBufferGetWidth(pixel) != 1920 || CVPixelBufferGetHeight(pixel) != 1080))
    self.failures++;
#endif
  if (self.received == 5)
    cameraResult(self.dataOnly ? @"dataFrames" : @"frames", pixel && self.accepted > 0 && !self.invalid && !self.failures);
  double now = NSProcessInfo.processInfo.systemUptime;
  if (self.received>1 && now-self.reported<0.5) return;
  self.reported = now;
  size_t stride = !pixel ? 0 : CVPixelBufferIsPlanar(pixel) ? CVPixelBufferGetBytesPerRowOfPlane(pixel,0)
                                                          : CVPixelBufferGetBytesPerRow(pixel);
  NSString *summary = [NSString stringWithFormat:@"%zu×%zu row %zu · %@\n%lu/%lu kept · bad PTS %lu · CI errors %lu",
      pixel ? CVPixelBufferGetWidth(pixel):0, pixel ? CVPixelBufferGetHeight(pixel):0, stride,
      pixel ? brightnessRange(pixel):@"No pixels", (unsigned long)self.accepted, (unsigned long)self.received,
      (unsigned long)self.invalid, (unsigned long)self.failures];
  self.report(self.received,summary);
}
@end

@interface CameraProbe : UIViewController <AVCapturePhotoCaptureDelegate>
@property(nonatomic,strong) UISegmentedControl *order;
@property(nonatomic,strong) AVCapturePhotoOutput *photo;
@property(nonatomic,strong) ProbeSamples *samples;
@property(nonatomic,copy) NSString *still;
@property(nonatomic, strong) UIView *viewfinder;
@property(nonatomic, strong) UILabel *status;
@property(nonatomic, strong) UISegmentedControl *lens;
@property(nonatomic, strong) UISegmentedControl *format;
@property(nonatomic, strong) UIButton *toggle;
@property(nonatomic, strong) AVCaptureVideoPreviewLayer *preview;
@property(nonatomic, strong) AVCaptureSession *session;
@property(nonatomic, strong) AVCaptureVideoDataOutput *output;
@property(nonatomic, strong) dispatch_queue_t queue;
@property(nonatomic) NSUInteger generation, frames;
@property(nonatomic) BOOL active;
#if IDROID_SESSION_TEST
@property(nonatomic, weak) UIStackView *probeControls;
@property(atomic) BOOL dataOnly;
@property(nonatomic) BOOL fullHD;
#endif
- (void)tap;

@end

@implementation CameraProbe
- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemBackgroundColor;
  self.queue = dispatch_queue_create("dev.idroid.tests.camera", DISPATCH_QUEUE_SERIAL);
  self.viewfinder = [UIView new];
  self.viewfinder.backgroundColor = UIColor.blackColor;
  self.viewfinder.clipsToBounds = YES;
  [self.viewfinder addGestureRecognizer:[[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(meter:)]];
  self.viewfinder.layer.cornerRadius = 14;
  self.lens = [[UISegmentedControl alloc] initWithItems:@[@"Back", @"Front", @"B UW", @"F UW", @"B Tele", @"F Tele"]];
  self.format = [[UISegmentedControl alloc] initWithItems:@[@"BGRA", @"NV12", @"VGA B", @"VGA N"]];
  self.order = [[UISegmentedControl alloc] initWithItems:@[@"Discover first", @"Permission first"]];
  self.order.selectedSegmentIndex = 0;
  UILabel *control = [UILabel new];
  control.text = @"Checking Core Image…";
  dispatch_async(self.queue, ^{
    BOOL changed = cameraColorControl([CIContext contextWithOptions:nil]);
    dispatch_async(dispatch_get_main_queue(), ^{ control.text = changed ? @"Color bars → grayscale OK" : @"Color control failed"; });
  });
  self.lens.selectedSegmentIndex = self.format.selectedSegmentIndex = 0;
  self.toggle = [UIButton buttonWithType:UIButtonTypeSystem];
  [self.toggle setTitle:@"Start camera" forState:UIControlStateNormal];
  [self.toggle addTarget:self action:@selector(tap) forControlEvents:UIControlEventTouchUpInside];
  self.status = [UILabel new];
  self.status.numberOfLines = 5;
  self.status.font = [UIFont monospacedDigitSystemFontOfSize:13 weight:UIFontWeightMedium];
  self.status.text = @"Camera test\nNo photos or video will be saved.";
  UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:@[
      self.viewfinder, control, self.status, self.order, self.lens, self.format, self.toggle]];
  stack.axis = UILayoutConstraintAxisVertical;
  stack.spacing = 14;
  stack.translatesAutoresizingMaskIntoConstraints = NO;
  [self.view addSubview:stack];
#if IDROID_SESSION_TEST
  // Leave a plain backdrop under the system camera alert, without
  // overlapping text from the controls or the black viewfinder.
  self.probeControls = stack;
  stack.hidden = YES;
#endif
  UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
  [NSLayoutConstraint activateConstraints:@[
      [stack.topAnchor constraintEqualToAnchor:safe.topAnchor constant:12],
      [stack.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor constant:-12],
      [stack.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:20],
      [stack.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-20],
      [self.status.heightAnchor constraintEqualToConstant:92],
      [self.toggle.heightAnchor constraintEqualToConstant:44]]];
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(background:)
      name:UIApplicationDidEnterBackgroundNotification object:nil];
}

#if IDROID_SESSION_TEST
- (void)sessionFailed:(NSNotification *)note {
  NSError *error = note.userInfo[AVCaptureSessionErrorKey];
  BOOL data = self.dataOnly;
  cameraIssue(data ? @"dataError" : @"error", error);
  if ([error isKindOfClass:NSError.class])
    cameraIssue(data ? @"dataUnderlying" : @"underlying", error.userInfo[NSUnderlyingErrorKey]);
}
- (void)sessionInterrupted:(NSNotification *)note {
  NSNumber *reason = note.userInfo[AVCaptureSessionInterruptionReasonKey];
  NSInteger code = [reason isKindOfClass:NSNumber.class] ? reason.integerValue : -1;
  NSString *value = code >= 0 && code <= 99 ? @(code).stringValue : @"other";
  [value writeToFile:stagePath(@"interrupted") atomically:YES encoding:NSUTF8StringEncoding error:nil];
}
- (void)sessionStarted:(NSNotification *)note {
  cameraResult(self.dataOnly ? @"dataStarted" : @"started", YES);
}
// On an explicit request from the pattern runner, compare the same input,
// format and video data output without AVCaptureVideoPreviewLayer. Do not
// request access again or start another capture while in the background.
- (BOOL)canCompare:(AVCaptureSession *)session {
  UIWindowScene *scene = self.view.window.windowScene;
  return self.active && self.session == session && !self.photo && !self.frames && !session.interrupted &&
      scene && scene.activationState == UISceneActivationStateForegroundActive &&
      [AVCaptureDevice authorizationStatusForMediaType:AVMediaTypeVideo] == AVAuthorizationStatusAuthorized;
}
- (void)waitForComparison:(AVCaptureSession *)session tries:(NSUInteger)tries {
  if (!tries || self.session != session || self.frames || self.dataOnly) return;
  if (![NSFileManager.defaultManager removeItemAtPath:stagePath(@"compare") error:nil]) {
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 2), dispatch_get_main_queue(), ^{
      [self waitForComparison:session tries:tries-1];
    });
    return;
  }
  if (![self canCompare:session]) return;
  dispatch_async(self.queue, ^{
    [session stopRunning];
    dispatch_async(dispatch_get_main_queue(), ^{
      if (![self canCompare:session]) return;
      self.dataOnly = YES;
      self.preview.session = nil;
      [self.preview removeFromSuperlayer];
      self.preview = nil;
      ProbeSamples *samples = [ProbeSamples new];
      samples.dataOnly = YES;
      samples.fullHD = self.samples.fullHD;
      samples.report = self.samples.report;
      self.samples = samples;
      [self.output setSampleBufferDelegate:samples queue:dispatch_queue_create("camera.data", DISPATCH_QUEUE_SERIAL)];
      cameraResult(@"dataReady", YES);
      dispatch_async(self.queue, ^{
        [session startRunning];
        cameraResult(@"dataRunning", session.running);
      });
    });
  });
}
- (void)waitForCaptureRequest:(NSUInteger)tries {
  if (!tries || self.generation || !self.view.window) return;
  if ([[NSFileManager defaultManager] removeItemAtPath:stagePath(@"start") error:nil]) {
    // The disposable build only sees the host's generated pattern.
    self.fullHD = [[NSFileManager defaultManager] removeItemAtPath:stagePath(@"fullHD") error:nil];
    NSFileManager *files = NSFileManager.defaultManager;
    if ([files removeItemAtPath:stagePath(@"front") error:nil]) self.lens.selectedSegmentIndex = 1;
    else if ([files removeItemAtPath:stagePath(@"ultra-wide") error:nil]) self.lens.selectedSegmentIndex = 2;
    self.format.selectedSegmentIndex =
        self.fullHD && [files removeItemAtPath:stagePath(@"photo") error:nil] ? 1 : 3;
    [self tap];
    return;
  }
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 2), dispatch_get_main_queue(), ^{
    [self waitForCaptureRequest:tries - 1];
  });
}
- (void)viewDidAppear:(BOOL)animated {
  [super viewDidAppear:animated];
  cameraResult(@"ready", YES);
  [self waitForCaptureRequest:80];
}
#endif

- (void)viewDidLayoutSubviews {
  [super viewDidLayoutSubviews];
  self.preview.frame = self.viewfinder.bounds;
}

- (void)meter:(UITapGestureRecognizer *)tap {
  if (!self.active || !self.preview) return;
  CGPoint point = [self.preview captureDevicePointOfInterestForPoint:[tap locationInView:self.viewfinder]];
  if (!(point.x >= 0 && point.x <= 1 && point.y >= 0 && point.y <= 1)) return;
  AVCaptureSession *session = self.session;
  dispatch_async(self.queue, ^{
    AVCaptureDeviceInput *input = (AVCaptureDeviceInput *)session.inputs.firstObject;
    AVCaptureDevice *camera = input.device;
    if (!session.running || ![camera lockForConfiguration:NULL]) return;
    if (camera.focusPointOfInterestSupported && [camera isFocusModeSupported:AVCaptureFocusModeAutoFocus]) {
      camera.focusPointOfInterest = point;
      camera.focusMode = AVCaptureFocusModeAutoFocus;
    }
    if (camera.exposurePointOfInterestSupported && [camera isExposureModeSupported:AVCaptureExposureModeContinuousAutoExposure]) {
      camera.exposurePointOfInterest = point;
      camera.exposureMode = AVCaptureExposureModeContinuousAutoExposure;
    }
    [camera unlockForConfiguration];
  });
}

- (void)background:(NSNotification *)note {
  cameraResult(@"background", YES);
  if (self.active) [self stop:@"Stopped in background. Tap Start to resume."];
}

- (void)stop:(NSString *)result {
  self.active = NO;
  self.generation++;
  AVCaptureSession *session = self.session;
  [self.output setSampleBufferDelegate:nil queue:NULL];
  self.output = nil;
  self.photo = nil;
  self.samples = nil;
  self.session = nil;
  [self.preview removeFromSuperlayer];
  self.preview = nil;
  if (session) dispatch_async(self.queue, ^{ [session stopRunning]; });
  self.lens.enabled = self.format.enabled = self.order.enabled = YES;
  [self.toggle setTitle:@"Start camera" forState:UIControlStateNormal];
  self.status.text = result;
}

- (void)tap {
  if (self.active) {
    [self stop:[NSString stringWithFormat:@"Stopped after %lu frames.", (unsigned long)self.frames]];
    return;
  }
  self.active = YES;
  self.frames = 0;
  self.lens.enabled = self.format.enabled = self.order.enabled = NO;
  [self.toggle setTitle:@"Stop camera" forState:UIControlStateNormal];
  self.status.text = @"Waiting for camera permission…";
  NSUInteger attempt = ++self.generation;
  BOOL scan = self.order.selectedSegmentIndex == 0;
  dispatch_async(self.queue, ^{
    NSString *before = scan ? discover() : @"permission first";
    cameraResult(@"requested", YES);
    [AVCaptureDevice requestAccessForMediaType:AVMediaTypeVideo completionHandler:^(BOOL allowed) {
      cameraResult(@"allowed", allowed);
      dispatch_async(dispatch_get_main_queue(), ^{
#if IDROID_SESSION_TEST
        self.probeControls.hidden = NO;
#endif
        if (attempt != self.generation) return;
        if (!allowed) { [self stop:@"Access denied. Retry after granting in iOS."]; return; }
        [self configure:attempt before:before];
      });
    }];
  });
}

- (void)configure:(NSUInteger)attempt before:(NSString *)before {
  NSInteger lens = self.lens.selectedSegmentIndex;
  AVCaptureDevicePosition pos = lens%2 ? AVCaptureDevicePositionFront : AVCaptureDevicePositionBack;
  AVCaptureDeviceType type = lensTypes()[lens/2];
  NSInteger mode = self.format.selectedSegmentIndex;
  BOOL photoMode = mode<2;
  OSType requested = mode%2 ? kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange : kCVPixelFormatType_32BGRA;
  self.status.text = @"Starting camera…";
  dispatch_async(self.queue, ^{
    NSString *after = discover();
    AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithDeviceType:type mediaType:AVMediaTypeVideo position:pos];
    cameraResult(@"lens", device.position == pos && [device.deviceType isEqual:type]);
    BOOL fallback = !device && lens>=2;
    if (fallback) device = [AVCaptureDevice defaultDeviceWithDeviceType:AVCaptureDeviceTypeBuiltInWideAngleCamera
        mediaType:AVMediaTypeVideo position:pos];
    NSString *inventory = [NSString stringWithFormat:@"%@ → %@%@",before,after,fallback ? @" · wide fallback":@""];
    NSError *error = nil;
    AVCaptureDeviceInput *input = device ? [AVCaptureDeviceInput deviceInputWithDevice:device error:&error] : nil;
    AVCaptureSession *session = [AVCaptureSession new];
    AVCapturePhotoOutput *photo = photoMode ? [AVCapturePhotoOutput new] : nil;
    AVCaptureVideoDataOutput *out = [AVCaptureVideoDataOutput new];
    NSString *failure = nil;
    [session beginConfiguration];
    if (!device) failure = @"No camera on this side.";
    else if (!input || ![session canAddInput:input]) failure = error.localizedDescription ?: @"Input unavailable.";
    else {
      [session addInput:input];
      AVCaptureSessionPreset preset = photoMode ? AVCaptureSessionPresetPhoto : AVCaptureSessionPreset640x480;
#if IDROID_SESSION_TEST
      if (self.fullHD) preset = AVCaptureSessionPreset1920x1080;
#endif
      if (photoMode && ![session canSetSessionPreset:preset]) preset = AVCaptureSessionPreset1920x1080;
      if (![session canSetSessionPreset:preset]) failure = @"Preset unavailable.";
      else session.sessionPreset = preset;
      if (!failure && photo) {
        if ([session canAddOutput:photo]) [session addOutput:photo];
        else failure = @"Photo output rejected.";
      }
      if (!failure) {
        if ([session canAddOutput:out]) [session addOutput:out];
        else failure = @"Video output rejected.";
      }
      if (!failure) {
        out.alwaysDiscardsLateVideoFrames = YES;
        if (![out.availableVideoCVPixelFormatTypes containsObject:@(requested)]) failure = @"Pixel format unavailable.";
        else out.videoSettings = @{(__bridge id)kCVPixelBufferPixelFormatTypeKey:@(requested)};
      }
    }
    [session commitConfiguration];
#if IDROID_SESSION_TEST
    if (self.fullHD && !failure) {
      CMVideoFormatDescriptionRef description = device.activeFormat.formatDescription;
      CMVideoDimensions active = description ? CMVideoFormatDescriptionGetDimensions(description) : (CMVideoDimensions){0};
      cameraResult(@"activeHD", [session.sessionPreset isEqual:AVCaptureSessionPreset1920x1080] &&
                   active.width == 1920 && active.height == 1080);
    }
#endif
    CMVideoDimensions largest = {0,0};
    if (!failure && photo) {
      for (NSValue *size in device.activeFormat.supportedMaxPhotoDimensions) {
        CMVideoDimensions d = size.CMVideoDimensionsValue;
        if ((int64_t)d.width*d.height > (int64_t)largest.width*largest.height) largest=d;
      }
      if (largest.width) photo.maxPhotoDimensions = largest;
    }
    NSString *presetName = [session.sessionPreset isEqual:AVCaptureSessionPresetPhoto] ? @"Photo" :
                           ([session.sessionPreset isEqual:AVCaptureSessionPreset1920x1080] ? @"1080p" : @"VGA");
    dispatch_async(dispatch_get_main_queue(), ^{
      if (attempt != self.generation) return;
      cameraResult(@"configuration", failure == nil);
      if (failure) { [self stop:[NSString stringWithFormat:@"%@\n%@", inventory, failure]]; return; }
      self.session = session;
      self.output = out;
      self.photo = photo;
      self.still = photo ? @"pending" : @"video only";
      self.samples = [ProbeSamples new];
#if IDROID_SESSION_TEST
      self.samples.fullHD = self.fullHD;
#endif
      __weak CameraProbe *weakSelf = self;
      self.samples.report = ^(NSUInteger frames, NSString *summary) {
        dispatch_async(dispatch_get_main_queue(), ^{
          CameraProbe *probe = weakSelf;
          if (!probe || attempt != probe.generation) return;
          probe.frames = frames;
          probe.status.text = [NSString stringWithFormat:@"%@\n%@ · %@\n%@",inventory,presetName,probe.still,summary];
        });
      };
      [out setSampleBufferDelegate:self.samples queue:dispatch_queue_create("camera.samples",DISPATCH_QUEUE_SERIAL)];
      self.preview = [AVCaptureVideoPreviewLayer layerWithSession:session];
      self.preview.frame = self.viewfinder.bounds;
      self.preview.videoGravity = AVLayerVideoGravityResizeAspect;
      [self.viewfinder.layer addSublayer:self.preview];
      self.status.text = [inventory stringByAppendingString:@"\nWaiting for frames…"];
#if IDROID_SESSION_TEST
      NSNotificationCenter *events = NSNotificationCenter.defaultCenter;
      [events addObserver:self selector:@selector(sessionFailed:)
                     name:AVCaptureSessionRuntimeErrorNotification object:session];
      [events addObserver:self selector:@selector(sessionInterrupted:)
                     name:AVCaptureSessionWasInterruptedNotification object:session];
      [events addObserver:self selector:@selector(sessionStarted:)
                     name:AVCaptureSessionDidStartRunningNotification object:session];
      UIWindowScene *scene = self.view.window.windowScene;
      cameraResult(@"foreground", scene && scene.activationState == UISceneActivationStateForegroundActive);
      if (!photo) [self waitForComparison:session tries:120];
#endif
      dispatch_async(self.queue, ^{
#if IDROID_SESSION_TEST
        AVCaptureConnection *connection = [out connectionWithMediaType:AVMediaTypeVideo];
        cameraResult(@"enabled", connection.enabled);
#endif
        [session startRunning];
        cameraResult(@"running", session.running);
#if IDROID_SESSION_TEST
        cameraResult(@"interruption", session.interrupted);
        cameraResult(@"active", connection.active);
#endif
        if (photo && session.running) {
          AVCapturePhotoSettings *settings = [AVCapturePhotoSettings photoSettings];
          if (largest.width) settings.maxPhotoDimensions = largest;
          cameraResult(@"shutter", YES);
          [photo capturePhotoWithSettings:settings delegate:self];
        }
      });
    });
  });
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 10*NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    if (attempt == self.generation && !self.frames)
      self.status.text = self.session ? @"No video in 10 s. Check Android access." : @"Setup still waiting.";
  });
}

- (void)captureOutput:(AVCapturePhotoOutput *)output didFinishProcessingPhoto:(AVCapturePhoto *)photo
                error:(NSError *)error {
#if IDROID_SESSION_TEST
  cameraIssue(@"photoError", error);
  cameraIssue(@"photoUnderlying", error.userInfo[NSUnderlyingErrorKey]);
  cameraResult(@"photoProcessed", !error && photo);
  NSData *bytes = error ? nil : photo.fileDataRepresentation;
  cameraResult(@"photoEncoded", bytes.length > 0);
  cameraResult(@"photoDecoded", matchesStill(bytes));
#endif
  CMVideoDimensions d = photo.resolvedSettings.photoDimensions;
  NSString *result = error ? error.localizedDescription : [NSString stringWithFormat:@"still %d×%d",d.width,d.height];
  dispatch_async(dispatch_get_main_queue(), ^{
    if (output == self.photo) self.still = result;
  });
}
@end

@interface ProbeScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end
@implementation ProbeScene
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
  self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
  self.window.rootViewController = [CameraProbe new];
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
