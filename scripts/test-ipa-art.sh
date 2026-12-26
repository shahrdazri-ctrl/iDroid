#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Run the desktop decoder cases on Android's libcore, which also ends a
# caller-supplied inflater when a normal InflaterInputStream is closed.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/dev/env/android-sdk}}"
jar="$sdk/platforms/android-37.0/android.jar"
if [ ! -f "$jar" ]; then jar="$sdk/platforms/android-37/android.jar"; fi
d8="${D8:-$sdk/build-tools/37.0.0/d8}"
adb=("${ADB:-adb}")
if [ -n "${ANDROID_ADB_SERVER_PORT:-}" ]; then adb+=(-P "$ANDROID_ADB_SERVER_PORT"); fi
adb+=(-s "${ANDROID_SERIAL:?Set ANDROID_SERIAL to the emulator or test device serial}")
out=$(mktemp -d)
remote=
cleanup() {
  if [[ $remote =~ ^/data/local/tmp/idroid-ipa-[a-zA-Z0-9]+$ ]]; then
    "${adb[@]}" shell "rm -f $remote/decoder.jar && rmdir $remote" || true
  fi
  rm -rf -- "$out"
}
trap cleanup EXIT
mkdir -p "$out/classes" "$out/dex"
javac --release 8 -encoding UTF-8 -d "$out/classes" \
  app/src/dev/idroid/panel/{InstallJobs,IpaExtraction,IpaPayload,IpaPreflight,IpaSpace}.java \
  tests/host/IpaPayloadTest.java
"$d8" --min-api 26 --lib "$jar" --output "$out/dex" "$out/classes/dev/idroid/panel/"*.class
zip -qj "$out/decoder.jar" "$out/dex/classes.dex"
remote=$("${adb[@]}" shell mktemp -d /data/local/tmp/idroid-ipa-XXXXXXXX)
[[ $remote =~ ^/data/local/tmp/idroid-ipa-[a-zA-Z0-9]+$ ]]
"${adb[@]}" push "$out/decoder.jar" "$remote/decoder.jar"
"${adb[@]}" shell "cd $remote && chmod 444 decoder.jar && dalvikvm64 -Djava.io.tmpdir=$remote -cp decoder.jar dev.idroid.panel.IpaPayloadTest --decoder"
