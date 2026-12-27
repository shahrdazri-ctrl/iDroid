#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Use the production APK's dex and compiled resources on an explicit AVD.
# Keep networking and the offline camera/installer checks in separate UIDs.
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-}" in
  --build-only) ;;
  "") [[ ${ANDROID_SERIAL:-} =~ ^emulator-[0-9]+$ ]] || {
    echo "Set ANDROID_SERIAL to a disposable Android emulator serial" >&2
    exit 1
  } ;;
  *) echo "usage: $0 [--build-only]" >&2; exit 2 ;;
esac
out=$(mktemp -d)
installed=false
package=dev.shahrdazri.s23lab.wireprobe
adb=("${ADB:-adb}")
if [ -n "${ANDROID_ADB_SERVER_PORT:-}" ]; then adb+=(-P "$ANDROID_ADB_SERVER_PORT"); fi
adb+=(-s "${ANDROID_SERIAL:-}")
cleanup() {
  if $installed; then "${adb[@]}" uninstall "$package" || true; fi
  rm -rf -- "$out"
}
trap cleanup EXIT
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/dev/env/android-sdk}}"
jar="$sdk/platforms/android-37.0/android.jar"
if [ ! -f "$jar" ]; then jar="$sdk/platforms/android-37/android.jar"; fi
bt=${ANDROID_BUILD_TOOLS:-$sdk/build-tools/37.0.0}
sources=tests/android-session
network=${IDROID_AVD_NETWORK:-0}
catalog=${IDROID_AVD_CATALOG:-0}
if [ "$catalog" = 1 ]; then
  [[ $network = 0 ]] || exit 1
  network=1
fi
if [ "$network" = 1 ]; then
  [[ ${IDROID_AVD_CAMERAS:-0} = 0 ]] || exit 1
  sources=tests/android-network
  package=dev.shahrdazri.s23lab.networkprobe
fi
manifest="$sources/AndroidManifest.xml"
instrument=()
if [[ ${IDROID_AVD_CAMERAS:-0} = 1 || ( $network = 1 && -z ${1:-} ) ]]; then
  # Only the workflow's disposable emulator. A local test can build the
  # network package but cannot run it or grant camera access.
  [[ ${GITHUB_ACTIONS:-} = true && ${GITHUB_EVENT_NAME:-} = workflow_dispatch &&
     ${ANDROID_SERIAL:-} = emulator-5588 && -n ${RUNNER_TEMP:-} &&
     ${ANDROID_AVD_HOME:-} = "$RUNNER_TEMP/s23-avd" && -z ${1:-} ]] || exit 1
  test "$("${adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" = 1
fi
if [ "${IDROID_AVD_CAMERAS:-0}" = 1 ]; then
  sed '/<application /i\    <uses-permission android:name="android.permission.CAMERA" />' "$manifest" > "$out/AndroidManifest.xml"
  manifest="$out/AndroidManifest.xml"
  instrument=(-e synthetic_camera 1)
fi
mkdir -p "$out"/{classes,dex,assets}
java=("$sources"/*.java)
if [ "$network" != 1 ]; then
  cp "${PROBE_DIR:-build/sideload}"/{LaunchProbe-1,CameraProbe,DevProbe}.ipa "$out/assets"
  if [ -f build/apk/assets/AppFinder.ipa ]; then
    unzip -p build/apk/idroid.apk assets/AppFinder.ipa > "$out/assets/AppFinder.ipa"
    cmp "$out/assets/AppFinder.ipa" build/apk/assets/AppFinder.ipa
  fi
  java+=(tests/android/{AudioEofTest,AudioVolumeReconnectTest}.java)
fi
"$bt/aapt2" link -I "$jar" --manifest "$manifest" \
    -o "$out/unsigned.apk" build/apk/res.zip
javac --release 8 -encoding UTF-8 -Xlint:-options -cp "$jar:build/apk/classes" \
    -d "$out/classes" "${java[@]}"
"$bt/d8" --min-api 26 --classpath build/apk/classes --lib "$jar" --output "$out/dex" \
    "$out/classes/dev/idroid/panel/"*.class
# Preserve every production class even if a future build needs multidex.
n=0
for dex in build/apk/dex/classes*.dex; do
  zip -jq "$out/unsigned.apk" "$dex"
  n=$((n+1))
done
cp "$out/dex/classes.dex" "$out/classes$((n+1)).dex"
zip -jq "$out/unsigned.apk" "$out/classes$((n+1)).dex"
arm="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang"
if [ "$network" = 1 ]; then
  mkdir -p "$out/lib/arm64-v8a"
  "${arm}++" -std=c++20 -static-libstdc++ -shared -O2 -fPIC -Wall -Werror -Wl,-z,defs -Wl,-z,max-page-size=16384 \
      "$sources/dns_probe.cpp" -o "$out/lib/arm64-v8a/libdnsprobe.so"
  (cd "$out"; zip -q0 unsigned.apk lib/arm64-v8a/libdnsprobe.so)
else
  # Exercise the same ARM64 library as the signed APK, including its Android
  # dependencies. A plain x86 image still gets the portable IPA check.
  mkdir -p "$out/lib/arm64-v8a" "$out/lib/x86_64"
  unzip -p build/apk/idroid.apk lib/arm64-v8a/libidroidpanel.so > "$out/lib/arm64-v8a/libidroidpanel.so"
  test -s "$out/lib/arm64-v8a/libidroidpanel.so"
  cc="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android26-clang"
  "$cc" -shared -O2 -fPIC -Wl,-z,max-page-size=16384 app/jni/ipa.c -o "$out/lib/x86_64/libidroidpanel.so"
  "$arm" -shared -O2 -fPIC -Wall -Werror -Wl,-z,defs -Wl,-z,max-page-size=16384 \
      "$sources/display_feed.c" -landroid -o "$out/lib/arm64-v8a/libdisplayfeed.so"
  (cd "$out"; zip -q0 unsigned.apk lib/*/libidroidpanel.so lib/arm64-v8a/libdisplayfeed.so assets/*.ipa)
fi
"$bt/zipalign" -P 16 4 "$out/unsigned.apk" "$out/aligned.apk"
# A throwaway test key, independent of all APK signing configuration.
keytool -genkeypair -alias test -dname "CN=Android test" -keyalg RSA -validity 2 \
    -keystore "$out/test.p12" -storepass android -keypass android
"$bt/apksigner" sign --ks "$out/test.p12" --ks-pass pass:android \
    --out "$out/test.apk" "$out/aligned.apk"
"$bt/apksigner" verify "$out/test.apk"
if [ "${1:-}" = --build-only ]; then
  echo "Android instrumentation APK compiled and verified"
  exit 0
fi
# adb install can replace an app implicitly, so also require a clean target.
if "${adb[@]}" shell pm path "$package" | grep -q '^package:'; then
  echo "The emulator already contains the test package" >&2
  exit 1
fi
abis=$("${adb[@]}" shell getprop ro.product.cpu.abilist64 | tr -d '\r')
if [ "$network" = 1 ]; then
  [[ ,$abis, == *,arm64-v8a,* ]] || exit 1
  "${adb[@]}" install -t --abi arm64-v8a "$out/test.apk"
  installed=true
  if [ "$catalog" = 1 ]; then
    timeout 130 "${adb[@]}" shell am instrument -w -e public_catalog 1 "$package/dev.idroid.panel.NetworkSession" | tee "$out/report"
    grep -q 'Passed Android public iPhone catalog checks' "$out/report"
  else
    timeout 150 "${adb[@]}" shell am instrument -w "$package/dev.idroid.panel.NetworkSession" | tee "$out/report"
    if grep -Eq 'Android resolver  gsa\.apple\.com  .*Android control ' "$out/report"; then
      # Compare the runner's own TLS stack on the same network. This sends
      # no HTTP request and cannot make a failed Android handshake pass.
      timeout 15 python3 - <<'PY' || echo "Runner TLS control unavailable"
import socket
import ssl

host = "gsa.apple.com"
try:
    context = ssl.create_default_context()
    with socket.create_connection((host, 443), timeout=5) as raw:
        with context.wrap_socket(raw, server_hostname=host):
            label = "TLS ok"
except ssl.SSLCertVerificationError as error:
    # OpenSSL's X509_V_ERR_* numbers are fixed. Never include a peer's
    # certificate, address or an exception message in the report.
    code = error.verify_code
    label = {2: "unknown issuer", 9: "early certificate", 10: "expired certificate",
             18: "self-signed leaf", 19: "untrusted root in chain",
             20: "unknown local issuer", 21: "unverified chain",
             23: "revoked certificate", 27: "untrusted certificate",
             62: "hostname mismatch"}.get(code, "certificate check")
    if type(code) is int and 0 < code < 256:
        label += f" (X509 {code})"
except ssl.SSLError:
    label = "TLS failure"
except OSError:
    label = "connection failure"
print("Runner TLS control", host, label, sep="  ")
PY
    fi
    grep -q 'Passed Android resolver and eight Apple TLS handshakes' "$out/report"
  fi
  exit 0
elif [[ ,$abis, == *,arm64-v8a,* ]]; then
  echo "Testing the signed build's ARM64 panel library"
  if [ ${#instrument[@]} -ne 0 ]; then instrument+=(-e synthetic_display 1); fi
  "${adb[@]}" install -t --abi arm64-v8a "$out/test.apk"
else
  echo "Testing the x86-64 IPA library"
  "${adb[@]}" install -t "$out/test.apk"
fi
installed=true
if [ ${#instrument[@]} -ne 0 ]; then
  "${adb[@]}" shell pm grant "$package" android.permission.CAMERA
fi
timeout 180 "${adb[@]}" shell am instrument -w "${instrument[@]}" "$package/dev.idroid.panel.AppleWireTest" | tee "$out/report"
grep -Eq 'Passed [0-9]+ Android pipe and IPA checks' "$out/report"
grep -q 'Passed 32 Android camera orientation checks' "$out/report"
if [ ${#instrument[@]} -ne 0 ]; then
  grep -q 'Passed Android synthetic camera streams and resume' "$out/report"
  grep -q 'Passed Android volume socket replay, reconnect and stale read checks' "$out/report"
  grep -q 'Passed 16 and 32 bit music startup with 32 leading frames and short clip fallback' "$out/report"
  grep -q 'Passed silent AudioTrack drain and music mode reconnect' "$out/report"
  if [[ ,$abis, == *,arm64-v8a,* ]]; then
    grep -q 'Passed Android FHD+ display detach, release and resume' "$out/report"
  fi
fi
