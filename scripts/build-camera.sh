#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu
cd "$(dirname "$0")/.."
dir=build/camera
provider=guest/camera/provider.m
if [ "${1:-}" = "--session-probe" ]; then
    dir=build/session-camera
    provider=tests/sideload/SessionCamera.m
fi
mkdir -p "$dir"
out="$dir/ISP.mediacapture"
# cameracaptured loads Core Media, CMCapture and CMCaptureDevice before the ISP factory.
xcrun --sdk iphoneos clang -arch arm64e -miphoneos-version-min=16.0 -O2 \
    -dynamiclib -Wl,-not_for_dyld_shared_cache -fno-objc-arc -fno-objc-msgsend-selector-stubs -framework Foundation -framework CoreMedia -framework CoreVideo \
    -framework Accelerate -framework CoreFoundation -framework VideoToolbox -Wl,-U,_BWCMSampleBufferCreateCopyWithNewPixelBuffer \
    -Wl,-U,_CMBaseObjectGetDerivedStorage,-U,_CMDerivedObjectCreate \
    -Wl,-U,_FigCaptureDeviceGetClassID,-U,_FigCaptureStreamGetClassID \
    -Wl,-install_name,/System/Library/MediaCapture/ISP.mediacapture \
    "$provider" guest/camera/preview-layer.m guest/camera/encoder.m -o "$out"
codesign -fs - "$out"

zoom="$dir/idroid-camera-zoom.dylib"
xcrun --sdk iphoneos clang -arch arm64e -miphoneos-version-min=16.0 -O2 \
    -dynamiclib -fno-objc-msgsend-selector-stubs -framework Foundation \
    -install_name /usr/libexec/idroid-camera-zoom.dylib guest/camera/CameraZoom.m -o "$zoom"
codesign -fs - "$zoom"
