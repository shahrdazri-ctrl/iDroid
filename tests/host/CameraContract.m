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

// Compare a generated color-bar image and its zero-saturation control without a camera.
static void color_control(void) {
  uint8_t bars[3][4] = {{255,0,0,255},{0,255,0,255},{0,0,255,255}};
  CGColorSpaceRef rgb = CGColorSpaceCreateDeviceRGB();
  CIImage *image = [CIImage imageWithBitmapData:[NSData dataWithBytes:bars length:sizeof bars]
      bytesPerRow:sizeof bars size:CGSizeMake(3,1) format:kCIFormatRGBA8 colorSpace:rgb];
  CIImage *gray = [image imageByApplyingFilter:@"CIColorControls"
                            withInputParameters:@{kCIInputSaturationKey:@0}];
  CIContext *ctx = [CIContext contextWithOptions:@{kCIContextUseSoftwareRenderer:@YES}];
  uint8_t a[3][4] = {}, b[3][4] = {};
  [ctx render:image toBitmap:a rowBytes:sizeof a bounds:image.extent format:kCIFormatRGBA8 colorSpace:rgb];
  [ctx render:gray toBitmap:b rowBytes:sizeof b bounds:image.extent format:kCIFormatRGBA8 colorSpace:rgb];
  CGColorSpaceRelease(rgb);
  for (int i=0; i<3; ++i) {
    printf("bar %d: %d,%d,%d -> %d,%d,%d\n", i,a[i][0],a[i][1],a[i][2],b[i][0],b[i][1],b[i][2]);
    assert(a[i][i]>240 && a[i][(i+1)%3]<15 && b[i][3]==255);
    assert(b[i][0]>0 && b[i][0]<240 && abs(b[i][0]-b[i][1])<=2 && abs(b[i][0]-b[i][2])<=2);
  }
  check(memcmp(a,b,sizeof a)!=0,"Core Image zero saturation changes pixels");
}

static NSDictionary *bgra_config(int w, int h) {
  NSDictionary *attrs = @{(id)kCVPixelBufferWidthKey:@(w), (id)kCVPixelBufferHeightKey:@(h),
      (id)kCVPixelBufferPixelFormatTypeKey:@(kCVPixelFormatType_32BGRA)};
  CVPixelBufferPoolRef pool = NULL;
  assert(!CVPixelBufferPoolCreate(NULL,NULL,(CFDictionaryRef)attrs,&pool));
  NSDictionary *config = @{@"BufferPool":(id)pool};
  CVPixelBufferPoolRelease(pool);
  return config;
}

// Replay byte-for-byte output of CameraLink. Only the test owns trace files.
static void replay(const char *file, bool single, bool bgra, bool videoOnly) {
  init_stream();
  CFTypeRef stream = CFSTR("replay");
  __block int frames=0, photos=0, accepted=0, changes=0, previous=-1;
  __block CMTime last=kCMTimeInvalid, kept=kCMTimeInvalid;
  int w = videoOnly ? 640:1920, h = videoOnly ? 480:1080;
  int sw = single ? 1920:4032, sh = single ? 1080:3024;
  FrameHandler photo = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTIME_IS_NUMERIC(pts) && CVPixelBufferGetWidth(pixel)==sw && CVPixelBufferGetHeight(pixel)==sh);
    assert(!CVPixelBufferLockBaseAddress(pixel,kCVPixelBufferLock_ReadOnly));
    assert(CVPixelBufferGetBytesPerRowOfPlane(pixel,0)>=sw);
    assert(*(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel,0)==81);
    assert(*(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel,1)==90);
    CVPixelBufferUnlockBaseAddress(pixel,kCVPixelBufferLock_ReadOnly);
    ++photos;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTIME_IS_NUMERIC(pts) && (!frames || CMTimeCompare(pts,last)>0));
    last=pts;
    frames++;
    assert(CVPixelBufferGetWidth(pixel)==w && CVPixelBufferGetHeight(pixel)==h);
    assert(!CVPixelBufferLockBaseAddress(pixel,kCVPixelBufferLock_ReadOnly));
    int first = -1;
    for (int i=0; i<3; ++i) {
      int x=(2*i+1)*w/6;
      int bar=-1;
      if (bgra) {
        size_t row=CVPixelBufferGetBytesPerRow(pixel);
        assert(row>=w*4);
        const uint8_t *p=(uint8_t *)CVPixelBufferGetBaseAddress(pixel)+(h-1)*row+4*x;
        assert(p[3]==255);
        for(int c=0;c<3;c++) if(p[2-c]>245) bar=c;
        assert(bar>=0 && p[(3-bar)%3]<10 && p[(4-bar)%3]<10);
      } else {
        size_t yRow=CVPixelBufferGetBytesPerRowOfPlane(pixel,0), uvRow=CVPixelBufferGetBytesPerRowOfPlane(pixel,1);
        assert(yRow>=w && uvRow>=w);
        uint8_t y=((uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel,0))[(h-1)*yRow+x];
        const uint8_t *uv=(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel,1)+(h/2-1)*uvRow+(x&~1);
        const int values[][3]={{81,90,240},{145,54,34},{41,240,110}};
        for(int c=0;c<3;c++) if(y==values[c][0] && uv[0]==values[c][1] && uv[1]==values[c][2]) bar=c;
        assert(bar>=0);
      }
      if(!i) first=bar;
      assert(bar==(first+i)%3);
    }
    CVPixelBufferUnlockBaseAddress(pixel,kCVPixelBufferLock_ReadOnly);
    if(previous!=first) ++changes;
    previous=first;
    if(accepted && CMTimeCompare(CMTimeSubtract(pts,kept),CMTimeMake(1,24))<0) return;
    kept=pts;
    CIImage *image = [CIImage imageWithCVPixelBuffer:pixel];
    assert(image && image.extent.size.width==w && image.extent.size.height==h);
    ++accepted;
  };
  NSDictionary *on = @{@"StillImage":@YES};
  set(stream,CFSTR("VideoOutputsEnabled"),(CFTypeRef)on);
  set(stream,CFSTR("VideoOutputHandlers"),(CFTypeRef)@{
      @"StillImage":@{@"PixelBufferHandler":[[photo copy] autorelease]},
      @"PrimaryScaler":@{@"PixelBufferHandler":[[data copy] autorelease]}});
  set(stream,CFSTR("VideoOutputConfigurations"),(CFTypeRef)@{
      @"StillImage":configuration(sw,sh), @"PrimaryScaler":bgra ? bgra_config(w,h):configuration(w,h)});
  set(stream,CFSTR("VideoOutputsEnabled"),(CFTypeRef)@{@"StillImage":@(!videoOnly),@"PrimaryScaler":@YES});
  FILE *input=fopen(file,"rb");
  assert(input);
  state.control=dup(fileno(input))+1;
  state.pumping=true;
  pump(CFRetain(stream),dup(fileno(input)),state.session,CFSTR("PortTypeBack"));
  fclose(input);
  printf("%s %dx%d %s frames=%d changes=%d accepted=%d photos=%d\n",
         file,w,h,bgra?"BGRA":"NV12",frames,changes,accepted,photos);
  check(photos==!videoOnly && changes==frames && accepted>=4 && accepted<frames,"still, bars and 24 Hz gate");
  check(frames==(single?9:8),"single-reader shutter also reaches video");
  stream_dispose(stream);
}

int main(void) {
  @autoreleasepool {
    negotiation();
    levels();
    color_control();
    replay("single.bin",true,true,false);
    replay("dual.bin",false,true,false);
    replay("dual.bin",false,false,false);
    replay("single.bin",true,false,true);
  }
  return failures != 0;
}
