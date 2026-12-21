// SPDX-License-Identifier: GPL-3.0-or-later
#import <CoreImage/CoreImage.h>

// Render generated bars independently of the capture session and its permissions.
static BOOL cameraColorControl(CIContext *ctx) {
  uint8_t bars[3][4] = {{255,0,0,255},{0,255,0,255},{0,0,255,255}};
  CGColorSpaceRef rgb = CGColorSpaceCreateDeviceRGB();
  CIImage *image = [CIImage imageWithBitmapData:[NSData dataWithBytes:bars length:sizeof bars]
      bytesPerRow:sizeof bars size:CGSizeMake(3,1) format:kCIFormatRGBA8 colorSpace:rgb];
  CIImage *gray = [image imageByApplyingFilter:@"CIColorControls"
                            withInputParameters:@{kCIInputSaturationKey:@0}];
  uint8_t a[3][4] = {}, b[3][4] = {};
  [ctx render:image toBitmap:a rowBytes:sizeof a bounds:image.extent format:kCIFormatRGBA8 colorSpace:rgb];
  [ctx render:gray toBitmap:b rowBytes:sizeof b bounds:image.extent format:kCIFormatRGBA8 colorSpace:rgb];
  CGColorSpaceRelease(rgb);
  for (int i=0; i<3; ++i) {
    printf("bar %d: %d,%d,%d -> %d,%d,%d\n", i,a[i][0],a[i][1],a[i][2],b[i][0],b[i][1],b[i][2]);
    if (a[i][i]<=240 || a[i][(i+1)%3]>=15 || b[i][3]!=255 ||
        b[i][0]==0 || b[i][0]>=240 || abs(b[i][0]-b[i][1])>2 || abs(b[i][0]-b[i][2])>2) return NO;
  }
  return memcmp(a,b,sizeof a)!=0;
}
