<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Galaxy S23 Ultra validation record

This record covers the S23 Lab fork after merging upstream `28f0e57`. It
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

## Follow-up checks against `1db2010`

- The installer indexed and read 250,000 deflated 256-byte entries with a
  64 MiB Java heap on Linux. Each entry had a unique name and a sequence
  byte. The reader checked sizes, CRCs and sequence. After one warm-up,
  median read time over three runs went from 393 ms to 225 ms. Indexing
  went from 44 ms to 19 ms. These measurements exclude output file writes,
  guest registration and launch. Ordered directories now use one 64-bit
  offset per entry and two fixed 64 KiB read windows. Unordered directories
  still sort by local offset to preserve duplicate ordering.
- A separate run of the temporary Camera2 simulator exercised 38 sessions
  with 686 previews and 152 stills after moving camera shutdown off the UI
  thread. A separate 450 ms simulated device close returned from pause in
  2.4 ms with all four shots delivered after resume. The simulator used
  synthetic images and stubbed optional metering controls.
- The pixel tests compare native and portable packing against an independent
  reference for NV12, NV21, separate planes, padding, crops and rotation.
  The macOS test compares direct BGRA conversion to the Core Video
  intermediate path byte for byte. The direct path saves one NV12 copy
  and scratch buffer at matching dimensions, 3,110,400 bytes at 1920×1080.

## Package and runtime checks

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

- Run the seven developer IPAs on a phone. A successful archive check
  cannot show that a guest app reached an interactive frame.
- On Galaxy S23 Ultra hardware, measure cold and warm shader compilation,
  presentation gaps at 60 and 120 Hz, memory pressure and temperature, and
  exercise the camera during interruptions and extended use.
- Use the same developer-supplied apps before and after the change. Record
  installation, launch, late interaction and resume separately. App groups,
  background services, remote sign-in, push, purchases and iCloud each need
  independent tests. Protected App Store executables remain unsupported.

## Instrument loading and playback

Test with an unencrypted app and local content first. A successful installation
does not establish that a sound pack is present or that a remote catalog works.
IPA installation history shows numeric app and minimum iOS versions from the
plist plus recognized audio and media frameworks in the required launch graph.
The summary omits optional and dynamically loaded frameworks. A question mark
means no numeric version was available.

1. Back up projects before changing APK signers. Select **Music recording**
   in Hardware, use wired headphones, and restart iOS. The switch replaces
   System audio effects. Microphone access remains a separate opt-in.
2. Create a local project with the built-in piano, play a sustained note and
   switch to drums. Test a second launch and a saved project. Compare that
   with a downloaded instrument separately. Try microphone recording only
   after granting access and restarting iOS.
3. If the instrument stalls, open **App launches and crashes** before
   restarting iDroid. The AudioLink line describes the latest music session
   in the Android process. Starts count playback bursts, recoveries count
   empty queues that needed refilling, and errors count failures with a
   track open. Last PCM is the age of the latest successful audio write.
   Silence counts as PCM and other apps can feed the same link. A dash
   means no completed audio packet was observed. Sharing includes these
   counters without recording any sound.

The 48 kHz music setting requests 576 initial silent frames instead of
1,200 and restores the longer cushion after starvation, subject to track
capacity. These are software buffering targets, not measured latency.
Android controls scheduling privileges and the physical audio route.
