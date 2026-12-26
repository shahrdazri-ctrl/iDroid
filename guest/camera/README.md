# Camera2 capture on the D27 guest

Build the arm64e guest provider with `scripts/build-camera.sh` before
`scripts/build-apk.sh`. The APK carries the provider. Before booting a new or
existing firmware root, the app enumerates front and rear Camera2 YUV outputs.
fwprep configures the D27 capture profile from that root, installs the provider
and publishes its IOKit services. The app keeps the profile found on first setup alongside the
configured file so later upgrades can regenerate either lens. It selects JPEG
when the guest user has not previously chosen an encoding. A first camera request prompts for
Android camera access.

The bridge sends NV12 preview and still buffers over a local socket. If Camera2
rejects the paired streams, it uses preview frames for still capture. During a
socket write, the bridge keeps just the most recent waiting preview. Still
images are delivered in order. Frame-rate updates cross the stream control socket
as `[6, minFps, maxFps]` so video capture can switch Camera2's
`CONTROL_AE_TARGET_FPS_RANGE` up to 60 fps on capable devices while keeping
default 30 fps behavior for photo and 30 fps video modes.

### Lens information on the Galaxy S23 Ultra

An iOS app can enumerate the camera and still fail to start when the
stream has no optical properties. The Android bridge reads sensor size,
aperture, focal length and focus range independently. It keeps valid
properties if another key is missing. The ultra-wide stream uses its
own physical sensor when Camera2 makes that sensor available.

For missing optical fields on a recognized S23 Ultra, the bridge estimates
the stream geometry from [Samsung's camera specifications](https://news.samsung.com/global/take-your-passions-further-with-the-new-samsung-galaxy-s23-series-designed-for-a-premium-experience-today-and-beyond)
and [published pixel pitches](https://www.gsmarena.com/samsung_galaxy_s23_ultra-12024.php).

| Stream | Camera | Pitch | Diagonal field of view | Aperture |
| --- | ---: | ---: | ---: | ---: |
| Back | 200 MP | 0.60 µm | 85° | f/1.7 |
| Ultra-wide | 12 MP | 1.40 µm | 120° | f/2.2 |
| Front | 12 MP | 1.12 µm | 80° | f/2.2 |

The estimate assumes a 4∶3 sensor, a centered crop and rectilinear
projection. Effective pixel pitch depends on output resolution.
Stabilization, distortion correction and sensor switching can change
the actual field of view. Applications needing precise measurements
should use a calibrated camera. The estimates do not create new lenses,
enable autofocus or change Camera2 controls.

## If the viewfinder stays black on a Galaxy S23 Ultra

1. Close any other camera or video call. In Android Quick Settings, check
   **Camera access**. The system can send black video even when the app has
   camera permission. Check the native Samsung Camera in good light and close it.
2. In iDroid **Settings → Hardware and permissions**, enable **iPhone camera**,
   tap **Android camera access** and allow access while using the app. Leave
   **High-resolution camera photos** and **Prefer ultra wide** off for this test.
   The latter only appears on supported devices.
3. Use normal boot with GPU acceleration and the **Auto** driver. The capture
   service needs GPU access. Safe mode disables the iPhone camera. Restart iOS
   after changing camera stream or rendering settings.
4. Try the stock iOS Camera, then the app. Allow the app to use the camera in
   iOS too. Verify back and front preview, a photo, a lens switch and returning
   to iDroid after briefly going to the Home Screen. If another process had the
   camera for a long time, close it and bring iDroid back to the foreground.

For a second check, use [CameraProbe](../../docs/sideload-testing.md#camera-probe)
to distinguish an app receiving frames from an app displaying a live view.
In the local diagnostic archive, inspect **Camera setup**, **Camera permission
granted** and **Camera bridge** in `device.txt`. A setup failure points to
provider preparation or camera enumeration. No stream request after opening
Camera points to the guest, permission or GPU path. A frame timeout means the
Android reader stopped delivering. Uniform black input means the sampled pixels
were black before transmission. Rising preview counts only establish successful
socket writes. The counters reset on a new guest connection. These fields
contain no images. Review the rest of the archive privately before sharing.

## Stream recovery and testing

Phones default to one Camera2 stream for preview and stills. This uses less
memory and limits still photos to the preview resolution. A 12 GB phone can
try a separate high-resolution stream when enabled. On an 8 GB Galaxy S23 Ultra,
the same opt-in allows a smaller JPEG stream with at least 2 GiB available
and at least 1 GiB above Android's low-memory threshold. The phone keeps a
single stream under memory pressure. The bridge sends NV12 through
a local socket, keeps only the newest waiting preview and delivers stills in
order. It commits dimensions with the first valid preview. After a restart,
it scales smaller frames to the negotiated dimensions.

A missing first preview after 5.5 seconds, a 3-second preview stall, or a missing
still after 5 seconds triggers a retry. The bridge drops the second reader,
then tries smaller streams and the default zoom if necessary. In this fallback
the requested ultra-wide view may be narrower. Retries back off and stop after
five attempts. A subsequent camera availability notification can wake a busy
device. Black frames alone never trigger a restart or a lens change.

The guest provider supports NV12 and BGRA output pools. Its viewfinder skips
closely spaced late frames downstream of the recording branch. It converts
NV12 to BGRA with vImage for BT.601 and BT.709 and falls back to VideoToolbox
for other matrices or if conversion fails. Inspect recording timestamps
separately from preview latency.

With adb connected to a development build, keep iDroid in front and close all
guest camera apps. This checks the host bridge for each advertised lens, then
reopens the first lens. It reports cadence, gaps, bursts and uniform black
frames without saving images. It does not exercise the guest compositor.

```sh
python3 spikes/camera/test-stream.py --package dev.shahrdazri.s23lab --burst --seconds 30 --rounds 3
```

For a slow reader test, add `--pause-reader 20` to the stream command and
use one round. On the pause message, briefly switch away and back three times.
After reading resumes, verify that previews and both stills arrive over the
original socket. The deliberate pause can make the reported average FPS
misleading. Use a separate run without pauses for timing.

A write blocked for 15 seconds or more causes the watchdog to release Camera2.
Foreground returns wait for queued writes to finish before reopening. When
Android reports low memory during high-resolution capture, the current burst
finishes before the second reader retires. Later stills may have less detail
even though the guest continues to receive the negotiated dimensions.

For a 20-minute synthetic test without a device, run the following from the
repository root. It checks frame bytes through changes of layout, crop, size
and rotation. These timings measure the test machine.

```sh
mkdir -p build/camera-soak
javac --release 8 -d build/camera-soak app/src/dev/idroid/panel/Camera{Yuv,Scale}.java tests/android/CameraFrameSoak.java
java -Xmx160m -XX:MaxDirectMemorySize=96m -cp build/camera-soak dev.idroid.panel.CameraFrameSoak 1200
```

## Hardware AVC recording

For H.264 camera recordings the ISP registers a local VideoToolbox encoder (`encoder.m`, which
[screen mirroring](../airplay/README.md) uses as well, for HEVC).
It opens camera socket mode 8 through `/dev/idroid-camera-encoder`. Android
selects a hardware AVC encoder on API 29 or later by its advertised format,
dimensions and NV12 support. A black test frame must produce output without
lookahead. Its SPS and PPS configure the guest format, and the first real
frame requests a new keyframe. If setup fails, VideoToolbox can select the
original software encoder. An error after recording starts is reported to
the session so the movie does not mix two encoders' parameter sets.

The encoder accepts up to six outstanding frames so the first replies can
arrive while the capture graph drains. During hardware setup and the next
three continuous frames, the capture pool can grow from six to eighteen
buffers on demand at 30 fps (or thirty-two buffers at 60 fps). This gives the
synchronous codec probe ~400–500 ms headroom before the provider starts dropping
input. The guest supplies the
sample timestamps and drains the queue before completing the recording.
The bridge pairs replies with frames in submission order. A failed transfer
or invalid reply ends the session and reports the error for the remaining
frames and the final drain. Pausing the activity keeps the session open.
Closing the camera link disconnects all encoder sessions.

Run `python3 spikes/camera/test-encoder.py --package dev.shahrdazri.s23lab` with
the app in front to test two hardware sessions of each codec, keyframes and chroma order
without opening either lens, and the bit rate of the HEVC one. The first session pauses for longer than the
socket handshake timeout before sending the final frame.

## Video zoom

On D27, CameraUI assumes a combined rear camera and reapplies a 2×
conversion when rebuilding the capture graph. CameraZoom.m loads only
in the system Camera app and uses a 1× conversion for the separate wide
stream published by fwprep.

CameraZoom.m also forwards rear `AVCaptureFigVideoDevice` zoom changes over
`/dev/idroid-camera-zoom` (`camera.sock` mode 10) to Android Camera2's
`CONTROL_ZOOM_RATIO` (scaled relative to the active lens baseline, such as 0.6× for
ultra-wide). Mode 10 opens with a 4-byte max-zoom handshake so unsupported devices keep
iOS digital zoom and requests above the host limit retain only the residual digital crop.
Timed ramps step exponentially on a dedicated background queue and honor cancellation.

With the phone stationary, switch Video from 720p to 4K and back at
30 fps. Check both the framing and the zoom label at 1×, then repeat
at a manually selected zoom. Changing frame rate should also preserve zoom.
