#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later

# Native Linux Metal test host for the disposable iPhone session. Build the
# same wire protocol and patched Vulkan backend as the APK, without an
# Android window. Keep Linux binaries out of build/gpu/host (APK inputs).
# First run scripts/gpu-sources.sh reims-vgpu metal2vulkan.
set -eu
. "$(dirname "$0")/../gpu/env.sh"
gpu_check_m2v
H=$GPU_OUT/offscreen
mkdir -p "$H"
(
    cd "$RVG"
    export CARGO_PROFILE_DEV_DEBUG=0
    cargo rustc --locked -p reims-vgpu-c --lib --crate-type cdylib \
        -- -C link-arg=-Wl,-soname,libreims_vgpu_c.so
    cargo build --locked -p reims-vgpu-vulkan --bin reims-vgpu-compile
    install -m 755 target/debug/libreims_vgpu_c.so target/debug/reims-vgpu-compile "$H/"
)
"${CXX:-clang++}" -std=c++17 -O2 -Wall -Wextra -Werror -Wno-unused-parameter \
    -I "$RVG/crates/reims-vgpu-graphics/include" -I "$RVG/crates/reims-vgpu-c/include" \
    -I "$RVG/guest/kext/src" -I "$REPO/kernel" "$REPO/gpu/host/gpu-host.cpp" \
    -o "$H/gpu-host" -L "$H" -lreims_vgpu_c -ldl -pthread -Wl,-rpath,'$ORIGIN'
echo "built $H/gpu-host"
