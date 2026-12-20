<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Galaxy S23 Ultra validation record

This record covers the S23 Lab fork after merging upstream `9aed50d`. It
separates Linux host results from checks that need a Samsung phone or Xcode.
For first setup, keeping an existing installation and running the guest apps,
see [sideload testing](sideload-testing.md).

## Camera recovery

The test used the production Java CameraLink with simulated Camera2 services
and a local socket. A test reader checked announced dimensions, frame tags,
increasing timestamps, sample luma and chroma values, and still counts. Test
data consisted of generated buffers. No camera hardware was attached.

| Stimulus | Observed before the fix | Observed after the fix |
| --- | --- | --- |
| Stop consuming frames for about 20 seconds and switch away and back three times | Four camera opens while the reader was blocked | One initial open, then one reopen after reading resumed. All four shots arrived. |
| Send one pressure warning during a burst | The second reader stayed allocated | The burst finished, then the stream switched to the single-reader profile. The original 4032 × 3024 wire size was preserved by scaling. |
| Throw while reading display mode, available rotate-and-crop modes or burst capabilities, or add a null size among valid sizes | No preview before the test timeout | Each test delivered at least 12 previews and four shots. Missing burst metadata selected a single reader. |

Across 86 simulated sessions the reader received 1,651 previews and 344 stills.
The cases also included missing image planes, camera disconnects, withheld
permission then regrant, a silent camera, rejected stream pairs and uniform
black input. A uniform black test passes when the app detects and reports
the condition without trying to override Android privacy settings.

The integration harness was temporary. The persistent regression checks in
`CameraStreamTest` cover write completion, repeated foreground transitions,
shutter ordering and low-memory retirement. To repeat the stalled-reader
test over adb on a debug build, follow [the camera guide](../guest/camera/README.md#stream-recovery-and-testing).
For guest rendering, compare CameraProbe's received count and brightness
range with its preview while pointing at a moving, well-lit subject.

## Package and runtime checks

A local fallback build uses the rebuilt ARM64 kernel, Android panel and
Vulkan renderer. Guest components built with Xcode and the bundled Mesa
drivers came from the previous successful APK at `bda3ffa`. Its camera
provider predates the optional focus and exposure commands. A fresh APK
workflow run is needed for those commands and the revised test IPAs.

The APK job checks the Android package and launcher, signature, ZIP alignment
and final payload. The payload checker verifies ARM64 load segments, required
files, executable names in nine guest bundles and matching graphics wire
versions. The checker can also be run independently.

```sh
python3 scripts/verify-full-apk.py build/apk/idroid.apk
```

In a downloaded Actions artifact, verify the APK checksum using the included
`.sha256` file and compare the signer digest with the installed build before
updating. The workflow can generate a new key on each run. Keep a copy of
important test data outside the guest.

## Still to verify

- Run the Mac camera-output checks, compile all seven developer IPAs and run
  the ARM64 guest suite. A successful archive check cannot show that a guest
  app reached an interactive frame.
- On Galaxy S23 Ultra hardware, measure cold and warm shader compilation,
  presentation gaps at 60 and 120 Hz, memory pressure and temperature, and
  exercise the camera during interruptions and extended use.
- Use the same developer-supplied apps before and after the change. Record
  installation, launch, late interaction and resume separately. App groups,
  background services, remote sign-in, push, purchases and iCloud each need
  independent tests. Protected App Store executables remain unsupported.
