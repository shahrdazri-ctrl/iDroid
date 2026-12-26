#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Opt-in host tests using the classes and resources of the last APK build.
# No changes to the device, Android SDK or app build. See docs/sideload-testing.md.
set -euo pipefail
cd "$(dirname "$0")/.."
out="$PWD/build/phone-ui"
sdk="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
jar="$sdk/platforms/android-37.0/android.jar"
if [ ! -f "$jar" ]; then jar="$sdk/platforms/android-37/android.jar"; fi
if [ ! -f build/apk/base.apk ] || [ ! -d build/apk/classes ] || [ ! -f "$jar" ]; then
  echo "Build the app with scripts/build-apk.sh and SDK 37 first" >&2
  exit 1
fi

deps() {
  mvn -B -ntp -f tests/android-ui/pom.xml "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:$1" "${@:2}"
}
mkdir -p "$out"/{sdk,lib,classes/com/android/tools}
deps copy-dependencies "-DoutputDirectory=$out/lib"
for aar in "$out"/lib/*.aar; do
  unzip -p "$aar" classes.jar > "${aar%.aar}.jar"
done
# The framework versions selected by Robolectric 4.18.1 for APIs 36 and 37.
for v in 16-robolectric-13921718-2-i7 17-robolectric-16653203-i7; do
  deps copy "-Dartifact=org.robolectric:android-all-instrumented:$v" "-DoutputDirectory=$out/sdk"
done

# Match aapt2 --rename-manifest-package. It keeps the source Java classes
# fully qualified while assigning the fork its separate package name.
sed -e 's/android:name="\./android:name="dev.idroid.panel./g' \
    -e 's/package="dev.idroid.panel"/package="dev.shahrdazri.s23lab"/' \
    app/AndroidManifest.xml > "$out/AndroidManifest.xml"
cat > "$out/classes/com/android/tools/test_config.properties" <<EOF
android_resource_apk=$PWD/build/apk/base.apk
android_merged_manifest=$out/AndroidManifest.xml
android_custom_package=dev.shahrdazri.s23lab
android_merged_resources=$PWD/app/res
android_merged_assets=$PWD/build/apk/assets
EOF
# Always exercise the current APK classes. Locally staged copies in an
# older test output directory must not shadow a fresh build.
classpath="$PWD/build/apk/classes:$out/classes:$out/lib/*:$PWD/app/libs/runtime/*:$jar"
javac -encoding UTF-8 -cp "$classpath" -d "$out/classes" tests/android-ui/*Test.java
# Robolectric closes AssetFileDescriptor through its FileDescriptor interceptor.
java --add-opens=java.base/java.io=ALL-UNNAMED -Xmx2g -Djava.awt.headless=true -Drobolectric.offline=true "-Drobolectric.dependency.dir=$out/sdk" \
  -cp "$classpath" org.junit.runner.JUnitCore dev.idroid.panel.AppleAppsTest dev.idroid.panel.CameraOptionsTest \
  dev.idroid.panel.IpaPickerTest dev.idroid.panel.PanelPacingTest
