// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang tests/host/CameraOutputsTest.m -framework Foundation -framework CoreMedia
//   -framework CoreVideo -framework Accelerate -o /tmp/camera-outputs && /tmp/camera-outputs
#import "../../guest/camera/provider.m"
#include <assert.h>

// Stand in for the private object factory. The pump and pixel pools are real.
static struct StreamState state;
void *CMBaseObjectGetDerivedStorage(CFTypeRef stream) { return &state; }
const void *FigCaptureDeviceGetClassID(void) { abort(); }
const void *FigCaptureStreamGetClassID(void) { abort(); }
int CMDerivedObjectCreate(CFAllocatorRef a, const void *b, const void *c, CFTypeRef *d) { abort(); }
#include "../../guest/camera/bgra.h"
bool cameraEncoderStarting(void) { return false; }
void registerVideoEncoder(OSType codec, NSString *identifier) {
  assert(codec == kCMVideoCodecType_H264 && identifier == nil);
}

static NSDictionary *pool_config(int width, int height, OSType format) {
  NSDictionary *attrs = @{(id)kCVPixelBufferWidthKey: @(width),
                          (id)kCVPixelBufferHeightKey: @(height),
                          (id)kCVPixelBufferPixelFormatTypeKey: @(format)};
  CVPixelBufferPoolRef pool = NULL;
  assert(!CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attrs, &pool));
  NSDictionary *config = @{@"BufferPool": (id)pool};
  CVPixelBufferPoolRelease(pool);
  return config;
}

static NSDictionary *configuration(int width, int height) {
  return pool_config(width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange);
}

static void test_dynamic_outputs(void) {
  @autoreleasepool {
    CFTypeRef stream = CFSTR("test");
    pthread_mutex_init(&state.lock, NULL);
    pthread_cond_init(&state.done, NULL);
    state.lockInit = true;
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    NSDictionary *af = @{@"hStart": @950, @"vStart": @0, @"width": @50, @"height": @50};
    NSDictionary *ae = @{@"hStart": @0, @"vStart": @950, @"width": @50, @"height": @50};
    set(stream, CFSTR("AFWindowParams"), (CFTypeRef)@[af]);
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@1024);
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@(NAN));
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@0);
    set(stream, CFSTR("AEWindowParams"), (CFTypeRef)ae);
    uint8_t commands[12];
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 11);
    assert(commands[0] == 248 && commands[5] == 108 && commands[6] == 135);
    close(pair[0]);
    close(pair[1]);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    preview_crop(&state, 1440, 1080);
    const uint8_t replay[] = {108, 135, 5, 160, 4, 56};
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == sizeof(replay));
    assert(!memcmp(commands, replay, sizeof(replay)));
    set(stream, CFSTR("ExposureBias"), NULL);
    set(stream, CFSTR("AEWindowParams"), NULL);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 6);
    assert(commands[0] == 96 && commands[1] == 248);
    close(pair[0]);
    close(pair[1]);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    // Only the surviving focus point is replayed, without the old +2 EV.
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 5);
    assert(commands[0] == 248);
    set(stream, CFSTR("AutoFocusNow"), (CFTypeRef)@YES);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 5);
    assert(commands[0] == 248);
    set(stream, CFSTR("AFWindowParams"), NULL);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 1);
    assert(commands[0] == 2 && !state.point && !state.bias);
    close(pair[0]);
    close(pair[1]);
    state.control = 0;
    __block int previews = 0, frames = 0, photos = 0;
    __block CMTime previewTime = kCMTimeInvalid;
    NSDictionary *previewOnly = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @NO};
    NSDictionary *both = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @YES};
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 1440);
      previewTime = pts;
      if (++previews == 1)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)both);
    };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 640 && CVPixelBufferGetHeight(image) == 480);
      assert(CMTIME_IS_VALID(pts) && CMTimeCompare(pts, previewTime) == 0);
      assert(!CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly));
      assert(*(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(image, 0) == 42);
      CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly);
      if (++frames == 2)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);
    };
    FrameHandler photo = ^(CVPixelBufferRef image, CMTime pts) { photos++; };
    NSDictionary *handlers = @{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
                               @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]},
                               @"StillImage": @{@"PixelBufferHandler": [[photo copy] autorelease]}};
    NSDictionary *configs = @{@"PrimaryScaler": configuration(1440, 1080),
                              @"Extra": configuration(640, 480), @"StillImage": configuration(16, 16)};
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)handlers);
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)configs);
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {16, 16}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    uint8_t *pixels = malloc(1440 * 1080 * 3 / 2);
    memset(pixels, 42, 1440 * 1080 * 3 / 2);
    for (int i = 0; i < 5; ++i) {
      uint8_t tag = i == 2;
      int64_t ts = 1000000000LL + i * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, sizes[tag].width * sizes[tag].height * 3 / 2, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    assert(previews == 4 && frames == 2 && photos == 1);
    stream_dispose(stream);
  }
}

static void init_stream(void) {
  assert(!state.lockInit && !state.properties && !state.defaults);
  pthread_mutex_init(&state.lock, NULL);
  pthread_cond_init(&state.done, NULL);
  state.lockInit = true;
}

static void test_stream_defaults(void) {
  init_stream();
  CFTypeRef stream = CFSTR("defaults");
  state.width = 1920;
  state.height = 1080;
  state.port = CFRetain(CFSTR("PortTypeBack"));
  state.unique = CFRetain(CFSTR("test back"));
  @autoreleasepool {
    state.defaults = [stream_defaults(&state) retain];
  }
  CFStringRef key = CFSTR("VideoOutputConfigurations");
  CFTypeRef initial = NULL;
  assert(!stream_copy(stream, key, NULL, &initial));
  assert([((NSDictionary *)initial)[@"PrimaryScaler"][@"Width"] intValue] == 1920);
  assert([((NSDictionary *)initial)[@"StillImage"][@"Height"] intValue] == 1080);
  for (int i = 0; i < 1024; ++i) {
    CFTypeRef value = NULL;
    assert(!stream_copy(stream, key, NULL, &value) && value == initial);
    CFRelease(value);
    assert(stream_copy(stream, CFSTR("Unknown"), NULL, &value) == -12784 && !value);
  }
  NSDictionary *override = @{@"PrimaryScaler": configuration(640, 480)};
  CFTypeRef current = NULL;
  assert(!set(stream, key, (CFTypeRef)override));
  assert(!stream_copy(stream, key, NULL, &current) && current == (CFTypeRef)override);
  CFRelease(current);
  assert(!set(stream, key, NULL));
  assert(!stream_copy(stream, key, NULL, &current) && current == initial);
  CFRelease(current);
  stream_dispose(stream);
  assert(!state.defaults && [((NSDictionary *)initial)[@"PrimaryScaler"][@"Width"] intValue] == 1920);
  CFRelease(initial);
  puts("camera: repeated profile reads, overrides, reset and lifetime: OK");
}

static void test_fps_and_flash_commands(void) {
  init_stream();
  CFTypeRef stream = CFSTR("fps-and-flash");
  state.front = false;
  state.maxFrameRate = 60;
  state.hasStillOutput = true;
  int pair[2];
  assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
  start_controls(&state, pair[0]);
  assert(!set(stream, CFSTR("MinimumFrameRate"), (CFTypeRef)@15));
  assert(!set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60));
  assert(!set(stream, CFSTR("StillImageCaptureNow"),
              (CFTypeRef)@{@"FlashMode": @"ForceFlashOn"}));
  assert(!set(stream, CFSTR("StillImageCaptureNow"),
              (CFTypeRef)@{@"FlashMode": @"ForceFlashOff"}));
  uint8_t commands[8];
  const uint8_t expected[] = {6, 15, 30, 6, 15, 60, 3, 1};
  assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == sizeof(expected));
  assert(!memcmp(commands, expected, sizeof(expected)));
  state.control = 0;
  close(pair[0]);
  close(pair[1]);
  stream_dispose(stream);
}

static FILE *small_frames(bool zeroTimestamps) {
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{16, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  uint8_t pixels[16 * 16 * 3 / 2];
  memset(pixels, 42, sizeof pixels);
  for (int i = 0; i < 3; ++i) {
    uint8_t tag = 0;
    int64_t ts = zeroTimestamps ? (i < 2 ? 0 : 1000000000000LL)
                                : 1000000000LL + i * 33333333LL;
    assert(fwrite(&tag, 1, 1, input) == 1);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  return input;
}

static void run_small_frames(CFTypeRef stream, bool zeroTimestamps) {
  FILE *input = small_frames(zeroTimestamps);
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
}

static void test_zero_timestamps(void) {
  init_stream();
  CFTypeRef stream = CFSTR("zero-timestamps");
  __block CMTime frameTime = kCMTimeInvalid;
  __block int previews = 0, extra = 0;
  CMTime before = CMClockGetTime(CMClockGetHostTimeClock());
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTIME_IS_VALID(pts));
    frameTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, frameTime) == 0);
    extra++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(16, 16), @"Extra": configuration(16, 16)});
  run_small_frames(stream, true);
  CMTime after = CMClockGetTime(CMClockGetHostTimeClock());
  assert(previews == 3 && extra == 3);
  // The first nonzero camera timestamp reanchors; it is not an absolute offset from zero.
  assert(CMTimeCompare(frameTime, before) >= 0 && CMTimeCompare(frameTime, after) <= 0);
  stream_dispose(stream);
}

static void test_bgra(void) {
  struct NV12Scratch scratch = {0};
  uint16_t cropW = 64, cropH = 48;
  uint8_t pixels[64 * 48 * 3 / 2];
  memset(pixels, 128, sizeof(pixels));
  // BT.601 video-range red. Check ordering and alpha after scaling.
  memset(pixels, 81, 64 * 48);
  for (int i = 64 * 48; i < sizeof(pixels); i += 2) {
    pixels[i] = 90;
    pixels[i+1] = 240;
  }
  CVPixelBufferRef direct = NULL, reference = NULL, source = NULL;
  assert(!CVPixelBufferCreate(NULL, 64, 48, kCVPixelFormatType_32BGRA, NULL, &direct));
  assert(!CVPixelBufferCreate(NULL, 64, 48, kCVPixelFormatType_32BGRA, NULL, &reference));
  assert(!CVPixelBufferCreate(NULL, 64, 48, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, NULL, &source));
  uint8_t frame[8 + sizeof(pixels)];
  for (size_t j = 8; j < sizeof(frame); ++j) frame[j] = (uint8_t)(j * 71 + j / 64);
  assert(fill_bgra(direct, frame + 8, 64, 48, &scratch, &cropW, &cropH) && !scratch.bytes);
  assert(fill_nv12(source, frame + 8, 64, 48, &cropW, &cropH) && camera_bgra(source, reference));
  assert(!CVPixelBufferLockBaseAddress(direct, kCVPixelBufferLock_ReadOnly));
  assert(!CVPixelBufferLockBaseAddress(reference, kCVPixelBufferLock_ReadOnly));
  for (size_t y = 0; y < 48; ++y) {
    const uint8_t *a = CVPixelBufferGetBaseAddress(direct), *b = CVPixelBufferGetBaseAddress(reference);
    assert(!memcmp(a + y * CVPixelBufferGetBytesPerRow(direct),
                   b + y * CVPixelBufferGetBytesPerRow(reference), 64 * 4));
  }
  CVPixelBufferUnlockBaseAddress(reference, kCVPixelBufferLock_ReadOnly);
  CVPixelBufferUnlockBaseAddress(direct, kCVPixelBufferLock_ReadOnly);
  CVPixelBufferRelease(direct);
  CVPixelBufferRelease(reference);
  CVPixelBufferRelease(source);
  for (int i = 0; i < 3; ++i) {
    CVPixelBufferRef bgra = NULL;
    size_t side = i < 2 ? 32 : 16;
    assert(!CVPixelBufferCreate(NULL, side, side, kCVPixelFormatType_32BGRA, NULL, &bgra));
    uint8_t *prev = scratch.bytes;
    assert(fill_bgra(bgra, pixels, 64, 48, &scratch, &cropW, &cropH));
    if (i) assert(prev == scratch.bytes);
    assert(cropW == 48 && cropH == 48 && scratch.capacity >= side * side * 3 / 2);
    assert(!CVPixelBufferLockBaseAddress(bgra, kCVPixelBufferLock_ReadOnly));
    uint8_t *p = CVPixelBufferGetBaseAddress(bgra);
    assert(p[0] < 6 && p[1] < 6 && p[2] > 249 && p[3] == 255);
    CVPixelBufferUnlockBaseAddress(bgra, kCVPixelBufferLock_ReadOnly);
    CVPixelBufferRelease(bgra);
  }
  free(scratch.bytes);
  puts("camera BGRA conversion, crop, scale and reuse: OK");
}

static void test_bgra_output(bool native) {
  init_stream();
  CFTypeRef stream = CFSTR("bgra");
  state.width = 32;
  state.height = 16;
  state.port = CFRetain(CFSTR("PortTypeFront"));
  state.unique = CFRetain(CFSTR("test"));
  state.defaults = [stream_defaults(&state) retain];
  CFTypeRef formats = NULL;
  assert(!stream_copy(stream, CFSTR("SupportedFormatsArray"), NULL, &formats));
  NSDictionary *outputs = ((NSArray *)formats)[0][@"SupportedOutputs"];
  NSNumber *bgra = @(kCVPixelFormatType_32BGRA);
  assert([outputs[@"PrimaryScaler"][@"SupportedPixelFormats"] containsObject:bgra]);
  assert(![outputs[@"StillImage"][@"SupportedPixelFormats"] containsObject:bgra]);
  CFRelease(formats);
  __block int previews = 0, frames = 0;
  __block CMTime previewTime = kCMTimeInvalid;
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    previewTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, previewTime) == 0);
    assert(CVPixelBufferGetPixelFormatType(pixel) == kCVPixelFormatType_32BGRA);
    assert(CVPixelBufferGetWidth(pixel) == (native ? 32 : 8));
    assert(CVPixelBufferGetHeight(pixel) == (native ? 16 : 8));
    assert(!CVBufferCopyAttachment(pixel, kCVImageBufferYCbCrMatrixKey, NULL));
    assert(!CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly));
    for (size_t y = 0; y < CVPixelBufferGetHeight(pixel); ++y) {
      const uint8_t *row = (const uint8_t *)CVPixelBufferGetBaseAddress(pixel)
                           + y * CVPixelBufferGetBytesPerRow(pixel);
      for (size_t x = 0; x < CVPixelBufferGetWidth(pixel); ++x) {
        const uint8_t *c = row + 4 * x;
        assert(c[0] <= 2 && c[1] <= 2 && c[2] >= 253 && c[3] == 255);
      }
    }
    CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);
    frames++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(32, 16), @"Extra": pool_config(native ? 32 : 8, native ? 16 : 8, kCVPixelFormatType_32BGRA)});
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{32, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  // BT.601 video-range red. In the resized case, the dark sides must be cropped.
  uint8_t pixels[32 * 16 * 3 / 2];
  for (int i = 0; i < 32 * 16; ++i)
    pixels[i] = (native || (i % 32 >= 8 && i % 32 < 24)) ? 81 : 16;
  for (int i = 32 * 16; i < sizeof pixels; i += 2) {
    pixels[i] = 90;
    pixels[i + 1] = 240;
  }
  for (int i = 1; i <= 3; ++i) {
    int64_t ts = i * 33333333LL;
    fputc(0, input);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
  assert(previews == 3 && frames == 3);
  stream_dispose(stream);
}

int main(void) {
  @autoreleasepool {
    assert(metering_command(CFSTR("ExposureTargetBias"), @0) == 96);
    assert(metering_command(CFSTR("ExposureTargetBias"), @(-7)) == 66);
    assert(metering_command(CFSTR("ExposureTargetBias"), @(NAN)) == 0);
    assert(metering_command(CFSTR("FocusPointOfInterest"), @{@"X": @0, @"Y": @0}) == 128);
    assert(metering_command(CFSTR("FocusPointOfInterest"), @{@"x": @1, @"y": @1}) == 255);
    assert(metering_command(CFSTR("ExposurePointOfInterest"), @{@"x": @0.5, @"y": @0.5}) == 196);
    assert(metering_command(CFSTR("ExposurePointOfInterest"), @{@"X": @1}) == 0);
    assert(metering_command(CFSTR("FocusPointOfInterest"), @{@"x": @2, @"y": @0}) == 0);
    test_bgra();
    test_dynamic_outputs();
    test_fps_and_flash_commands();
    test_bgra_output(true);
    test_bgra_output(false);
    test_zero_timestamps();
    test_zero_timestamps();  // A fresh stream starts its own source-frame clock.
    test_stream_defaults();
    puts("camera: NV12 and BGRA outputs, zero and nonzero source times, reopen: OK");
  }
  return 0;
}
