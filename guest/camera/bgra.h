// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "nv12.h"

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
  bool ok = !CVPixelBufferLockBaseAddress(image, 0);
  if (ok) {
    ok = nv12_to_bgra(planes, image, coefficients, full);
    CVPixelBufferUnlockBaseAddress(image, 0);
  }
  CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
  return ok;
}
