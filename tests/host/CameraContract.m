// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the provider with real Core Video buffers, without Fig or hardware.
#import <CoreImage/CoreImage.h>
#define main output_tests
#import "CameraOutputsTest.m"
#undef main

static int failures;
static void check(BOOL ok, const char *name) {
  printf("%s: %s\n", ok ? "PASS" : "FAIL", name);
  if (!ok) failures++;
}

static void negotiation(void) {
  init_stream();
  state.width = 1920;
  state.height = 1080;
  state.port = CFRetain(CFSTR("PortTypeBack"));
  state.unique = CFRetain(CFSTR("Back Camera"));
  CFTypeRef formats = NULL;
  CFTypeRef stream = CFSTR("contract");
  assert(!stream_copy(stream, CFSTR("SupportedFormatsArray"), NULL, &formats));
  NSDictionary *supported = [(NSArray *)formats firstObject][@"SupportedOutputs"];
  check([supported[@"PrimaryScaler"][@"SupportedPixelFormats"] containsObject:@(kCVPixelFormatType_32BGRA)],
        "video consumer can negotiate BGRA");
  CFRelease(formats);

  // A session can enable the photo output first, and supply its pool later.
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) { abort(); };
  NSDictionary *handler = @{@"PixelBufferHandler": [[data copy] autorelease]};
  NSMutableDictionary *props = [@{
    @"VideoOutputsEnabled": @{@"StillImage": @YES, @"PrimaryScaler": @YES},
    @"VideoOutputHandlers": @{@"PrimaryScaler": handler, @"StillImage": handler},
    @"VideoOutputConfigurations": @{@"PrimaryScaler": configuration(640, 480)}
  } mutableCopy];
  bool still;
  check(stream_outputs(props, &still, true).count == 1 && !still,
        "ready video starts while still pool is pending");
  props[@"VideoOutputConfigurations"] = @{};
  check(!stream_outputs(props, &still, true).count && !still, "no usable outputs is an error");
  [props release];
  stream_dispose(stream);
}

static void levels(void) {
  uint8_t wire[24];
  memset(wire, 128, sizeof wire);
  wire[0] = 16;
  wire[1] = 235;
  wire[16] = 16;
  wire[17] = 240;
  CVPixelBufferRef full = NULL, scratch = NULL;
  assert(!CVPixelBufferCreate(NULL, 4, 4, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, NULL, &full));
  assert(fill_output(full, wire, 4, 4, &scratch));
  assert(!CVPixelBufferLockBaseAddress(full, kCVPixelBufferLock_ReadOnly));
  uint8_t *y = CVPixelBufferGetBaseAddressOfPlane(full, 0);
  uint8_t *uv = CVPixelBufferGetBaseAddressOfPlane(full, 1);
  printf("420f Y=%d,%d UV=%d,%d\n", y[0], y[1], uv[0], uv[1]);
  check(y[0] == 0 && y[1] == 255 && uv[0] == 0 && uv[1] == 255 && uv[2] == 128,
        "420f expands video range and keeps neutral chroma");
  CVPixelBufferUnlockBaseAddress(full, kCVPixelBufferLock_ReadOnly);
  CVPixelBufferRelease(full);
}

int main(void) {
  @autoreleasepool {
    negotiation();
    levels();
  }
  return failures != 0;
}
