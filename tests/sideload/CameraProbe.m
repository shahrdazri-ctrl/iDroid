// SPDX-License-Identifier: GPL-3.0-or-later
#import <UIKit/UIKit.h>
#import <AVFoundation/AVFoundation.h>

// Compare an ordinary AVCaptureVideoPreviewLayer with a video-data consumer.
// Only the live frame count and a sparse brightness range leave the callback.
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

@interface CameraProbe : UIViewController <AVCaptureVideoDataOutputSampleBufferDelegate>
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
@property(nonatomic) double started, reported;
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
  self.lens = [[UISegmentedControl alloc] initWithItems:@[@"Back", @"Front", @"Ultra wide"]];
  self.format = [[UISegmentedControl alloc] initWithItems:@[@"NV12", @"BGRA"]];
  self.lens.selectedSegmentIndex = self.format.selectedSegmentIndex = 0;
  self.toggle = [UIButton buttonWithType:UIButtonTypeSystem];
  [self.toggle setTitle:@"Start camera" forState:UIControlStateNormal];
  [self.toggle addTarget:self action:@selector(tap) forControlEvents:UIControlEventTouchUpInside];
  self.status = [UILabel new];
  self.status.numberOfLines = 3;
  self.status.font = [UIFont monospacedDigitSystemFontOfSize:15 weight:UIFontWeightMedium];
  self.status.text = @"Camera test\nNo photos or video will be saved.";
  UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:@[
      self.viewfinder, self.status, self.lens, self.format, self.toggle]];
  stack.axis = UILayoutConstraintAxisVertical;
  stack.spacing = 14;
  stack.translatesAutoresizingMaskIntoConstraints = NO;
  [self.view addSubview:stack];
  UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
  [NSLayoutConstraint activateConstraints:@[
      [stack.topAnchor constraintEqualToAnchor:safe.topAnchor constant:12],
      [stack.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor constant:-12],
      [stack.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:20],
      [stack.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-20],
      [self.status.heightAnchor constraintEqualToConstant:64],
      [self.toggle.heightAnchor constraintEqualToConstant:44]]];
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(background:)
      name:UIApplicationDidEnterBackgroundNotification object:nil];
}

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
  if (self.active) [self stop:@"Stopped in background. Tap Start to resume."];
}

- (void)stop:(NSString *)result {
  self.active = NO;
  self.generation++;
  AVCaptureSession *session = self.session;
  [self.output setSampleBufferDelegate:nil queue:NULL];
  self.output = nil;
  self.session = nil;
  [self.preview removeFromSuperlayer];
  self.preview = nil;
  if (session) dispatch_async(self.queue, ^{ [session stopRunning]; });
  self.lens.enabled = self.format.enabled = YES;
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
  self.lens.enabled = self.format.enabled = NO;
  [self.toggle setTitle:@"Stop camera" forState:UIControlStateNormal];
  self.status.text = @"Waiting for camera permission…";
  NSUInteger attempt = ++self.generation;
  [AVCaptureDevice requestAccessForMediaType:AVMediaTypeVideo completionHandler:^(BOOL allowed) {
    dispatch_async(dispatch_get_main_queue(), ^{
      if (attempt != self.generation) return;
      if (!allowed) { [self stop:@"Camera permission denied in iOS."]; return; }
      [self configure:attempt];
    });
  }];
}

- (void)configure:(NSUInteger)attempt {
  AVCaptureDevicePosition pos = self.lens.selectedSegmentIndex != 1 ?
      AVCaptureDevicePositionBack : AVCaptureDevicePositionFront;
  AVCaptureDeviceType type = self.lens.selectedSegmentIndex == 2 ?
      AVCaptureDeviceTypeBuiltInUltraWideCamera : AVCaptureDeviceTypeBuiltInWideAngleCamera;
  OSType requested = self.format.selectedSegmentIndex == 0 ?
      kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange : kCVPixelFormatType_32BGRA;
  self.status.text = @"Starting camera…";
  dispatch_async(self.queue, ^{
    AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithDeviceType:type
        mediaType:AVMediaTypeVideo position:pos];
    NSError *error = nil;
    AVCaptureDeviceInput *input = device ? [AVCaptureDeviceInput deviceInputWithDevice:device error:&error] : nil;
    AVCaptureVideoDataOutput *out = [AVCaptureVideoDataOutput new];
    AVCaptureSession *session = [AVCaptureSession new];
    NSString *failure = nil;
    if (!device) failure = @"No camera on this side in iOS.";
    else if (!input || ![session canAddInput:input]) failure = error.localizedDescription ?: @"Input unavailable.";
    else {
      [session addInput:input];
      if ([session canSetSessionPreset:AVCaptureSessionPreset640x480])
        session.sessionPreset = AVCaptureSessionPreset640x480;
      if (![session canAddOutput:out]) failure = @"Video output unavailable.";
      else {
        [session addOutput:out];
        out.alwaysDiscardsLateVideoFrames = YES;
        if (![out.availableVideoCVPixelFormatTypes containsObject:@(requested)]) failure = @"Format unavailable. Try the other format.";
        else out.videoSettings = @{(__bridge id)kCVPixelBufferPixelFormatTypeKey: @(requested)};
      }
    }
    dispatch_async(dispatch_get_main_queue(), ^{
      if (attempt != self.generation) return;
      if (failure) { [self stop:failure]; return; }
      self.session = session;
      self.output = out;
      [out setSampleBufferDelegate:self queue:dispatch_get_main_queue()];
      self.preview = [AVCaptureVideoPreviewLayer layerWithSession:session];
      self.preview.frame = self.viewfinder.bounds;
      self.preview.videoGravity = AVLayerVideoGravityResizeAspect;
      [self.viewfinder.layer addSublayer:self.preview];
      self.status.text = @"Session configured. Waiting for frames…";
      dispatch_async(self.queue, ^{ [session startRunning]; });
    });
  });
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 10*NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    if (attempt == self.generation && self.frames == 0)
      self.status.text = self.session ? @"No frames in 10 s. Check camera access in Android." : @"iOS camera setup is still waiting.";
  });
}

- (void)captureOutput:(AVCaptureOutput *)output didOutputSampleBuffer:(CMSampleBufferRef)sample
       fromConnection:(AVCaptureConnection *)connection {
  if (output != self.output || !self.active) return;
  CVPixelBufferRef pixel = CMSampleBufferGetImageBuffer(sample);
  if (!pixel) return;
  double now = NSProcessInfo.processInfo.systemUptime;
  if (++self.frames == 1) self.started = now;
  else if (now - self.reported < 0.5) return;
  self.reported = now;
  self.status.text = [NSString stringWithFormat:@"%zu × %zu · %lu frames\n%.1f FPS received\n%@",
      CVPixelBufferGetWidth(pixel), CVPixelBufferGetHeight(pixel), (unsigned long)self.frames,
      (self.frames-1) / MAX(0.001, now-self.started), brightnessRange(pixel)];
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
