// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <Accelerate/Accelerate.h>
#include <CoreVideo/CoreVideo.h>

// Shared by the raw NV12 capture path and the preview's Core Video buffers.
static bool camera_bgra_planes(vImage_Buffer planes[2], CVPixelBufferRef image,
                               const vImage_YpCbCrToARGBMatrix *coefficients, bool full) {
  vImage_YpCbCrPixelRange range = {full ? 0 : 16, 128, full ? 255 : 235, full ? 255 : 240,
                                  255, 0, 255, 0};
  vImage_YpCbCrToARGB info;
  if (vImageConvert_YpCbCrToARGB_GenerateConversion(coefficients, &range, &info,
                                                    kvImage420Yp8_CbCr8, kvImageARGB8888, 0))
    return false;

  if (CVPixelBufferLockBaseAddress(image, 0)) return false;
  vImage_Buffer output = {CVPixelBufferGetBaseAddress(image), CVPixelBufferGetHeight(image),
                          CVPixelBufferGetWidth(image), CVPixelBufferGetBytesPerRow(image)};
  const uint8_t bgra[] = {3, 2, 1, 0};
  vImage_Error err = vImageConvert_420Yp8_CbCr8ToARGB8888(
      &planes[0], &planes[1], &output, &info, bgra, 255, kvImageDoNotTile);
  CVPixelBufferUnlockBaseAddress(image, 0);
  return err == kvImageNoError;
}

// A synchronous VideoToolbox transfer can wait on the same GPU that is
// processing the capture graph. Convert only the preview copy on the CPU.
static bool camera_bgra(CVPixelBufferRef source, CVPixelBufferRef image) {
  if (CVPixelBufferGetPlaneCount(source) != 2 ||
      CVPixelBufferGetPixelFormatType(image) != kCVPixelFormatType_32BGRA ||
      CVPixelBufferGetWidth(source) != CVPixelBufferGetWidth(image) ||
      CVPixelBufferGetHeight(source) != CVPixelBufferGetHeight(image)) return false;
  CFTypeRef matrix = CVBufferCopyAttachment(source, kCVImageBufferYCbCrMatrixKey, NULL);
  const vImage_YpCbCrToARGBMatrix *coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_601_4;
  if (matrix) {
    if (CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2))
      coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_709_2;
    else if (!CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4))
      coefficients = NULL;
    CFRelease(matrix);
  }
  if (!coefficients) return false;
  bool full = CVPixelBufferGetPixelFormatType(source) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange;
  if (CVPixelBufferLockBaseAddress(source, kCVPixelBufferLock_ReadOnly)) return false;
  vImage_Buffer planes[2];
  for (size_t i = 0; i < 2; i++)
    planes[i] = (vImage_Buffer){CVPixelBufferGetBaseAddressOfPlane(source, i),
                               CVPixelBufferGetHeightOfPlane(source, i),
                               CVPixelBufferGetWidthOfPlane(source, i),
                               CVPixelBufferGetBytesPerRowOfPlane(source, i)};
  bool ok = camera_bgra_planes(planes, image, coefficients, full);
  CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
  return ok;
}
