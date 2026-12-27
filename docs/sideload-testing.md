<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Reproducing an IPA launch failure

Use an unencrypted build supplied by its developer. Keep the exact app version,
iDroid commit, guest version, device, renderer, and optional tweak configuration
constant across comparisons. Test a clean configuration separately if possible.
Do not delete an existing app or its data to reproduce a failure. The Android
installer checks the staged bundle before handing it to iOS. App Store protected
executables require official authorization and cannot run here. For an app you
maintain, export an unencrypted ARM64 iOS device build from Xcode.

## Keeping the previous installation

S23 Lab installs as `dev.shahrdazri.s23lab` alongside the original iDroid.
Keep both installations. Check free space for a second guest before setup.
Each app has its own guest, permissions and settings. Reopen the guest Files
app in each installation to initialize local storage. To bring over documents,
use Android Files to **copy** a small test file from **On My iPhone** to
**S23 Lab · On My iPhone**. Verify the copy in the new guest before copying
more files. Keep the originals. This copies documents only. Reinstall your
development IPAs separately and use app-specific exports for private data.

Check the signing certificate digest in an APK artifact before updating. A
different signer cannot update an existing S23 Lab installation. Preserve
any data you need before switching test builds.

## On the phone

1. In **Settings → Apps and files**, select the IPA. Wait for **Registered in iOS**
   in the install history. Check the detail if registration failed or rolled back.
   Providers that only supply a stream require temporary space for the archive as well
   as the unpacked app. The temporary copy goes away when extraction ends.
2. Open the icon on the guest Home Screen. Record whether a real app screen appeared,
   what you tapped, whether it responded and whether it still responds after 30 seconds.
   A launch image, spinner, or a live process alone cannot establish this.
3. Open **Settings → Feedback and diagnostics → App launches and crashes**.
   The latest boot uses the last 256 KiB of the log. The previous boot uses the
   existing 64 KiB saved tail. Each shows at most 12 groups. One launch can produce
   several events. Only recognized paths with conservative display names appear.
   An empty list cannot establish success.
4. **Share without names** sends only event codes, counts and numbered aliases to the
   app you choose. Aliases group matching app or extension names within one report.
   The separate **Share logs** action can contain personal data. Review it locally first.

| Observation | What to check |
| --- | --- |
| LOAD with an errno | Check the selected ARM64 executable and device platform. Error 8 is an executable format error. |
| MAPPED followed by LIBRARY, SYMBOL or DYLD | dyld has been mapped. Compare the required libraries and symbols with the guest version. Check the staged Frameworks folder, including relative links. |
| ABORT, EXCEPTION, SIGTRAP, SIGSEGV or SIGILL | Match the process and time to the exception or fault in the local log. Use matching developer symbols. A signal alone does not identify the cause. |
| EXIT with a number | A process ended with a nonzero status. Early exits detected by the parent are included. Compare preceding LOAD or DYLD events. |
| WATCHDOG | A termination was requested. Check whether startup was waiting on IPC, rendering or a service. |
| MEMORY, GUEST or HOST | MEMORY records guest memory pressure. HOST 9 alone does not identify the sender. |
| MAPPED with no further events | Check for an interactive frame. Compare CPU and GPU separately on supported devices and inspect gpu-host.log. |

Run `scripts/triage-log.sh ikernel.log` on a local copy for additional context.
Registration, loader mapping, and a working UI are distinct milestones.

## Controlled test app

Download the **sideload-probes** artifact from the same GitHub Actions APK run,
or on a Mac with Xcode run `python3 scripts/ipa-smoke.py --build`. This builds
seven unencrypted test IPAs in `build/sideload/`. The two LaunchProbe builds
test installation and updates. Runner loads its build number from an
embedded library via a relative symlink. It writes only test results in its own
Documents directory. Use an isolated test guest with no existing LaunchProbe data.

1. Install LaunchProbe-1.ipa. Open it, confirm **Build 1 · Run 1**, tap once,
   keep it foregrounded and tap again after 30 seconds. Check for **Late tap recorded**.
2. Quit LaunchProbe from the guest app switcher. Reopen it, verify **Build 1 · Run 2**,
   and repeat both taps and the wait.
3. With build 1 still running, select LaunchProbe-2.ipa in Android. Check that install
   history asks you to close the app and that build 1 still responds. Close it in the
   iOS app switcher. The update should resume without reselecting the IPA. Wait for
   **Registered in iOS**, reopen, verify **Build 2 · Run 3** and
   repeat both taps and the wait. A reset run count indicates lost state.
4. Export LaunchTrials.json from LaunchProbe in the guest Files app. Run
   `python3 scripts/ipa-smoke.py --check LaunchTrials.json`. The check requires all
   three runs in order, the expected library versions, and a late interaction.
   The timer is elapsed uptime. Keep the app visible for the entire trial.

Repeat on an independent guest using another file provider. Exercise the CLI via
`scripts/install-ipa.sh` on a development device as described in development.md.
Make a separate negative update by removing the library from a **copy** of build 2.
Confirm that validation fails before replacement and that the prior app and data
remain available. The guest tests `ipaimage`, `iparunning` and `installtxn` cover image validation,
process matching and transaction recovery.

## Group container and share extension

In an isolated guest, install `GroupProbe-1.ipa` and open it. Confirm **Build 1 · Run 1**.
From guest Files, share a disposable file with **Read GroupProbe**. The extension
ignores the attachment and reads the marker through the shared file and shared
preferences. Its displayed build and run must match the parent. Record missing
extension registration separately from any on-screen error.

Close and reopen the parent, then repeat the share for **Build 1 · Run 2**.
Install `GroupProbe-2.ipa` over it and repeat for **Build 2 · Run 3**.
For a rollback check, try an invalid update on a disposable test guest and
verify that the previous build and its run counter remain available. Install
`IsolationProbe-1.ipa` to check that a separate app without the group entitlement
gets **Group unavailable as expected**. This checks only the fixture's own
test group. An unexpected result requires investigation before using real data.

## Camera probe

Install `CameraProbe.ipa` in the guest. This test app uses AVFoundation and
displays a live preview and a frame counter. It saves no photos or video.
The color control processes three generated bars with Core Image before opening the camera.
**Discover first** queries wide, ultra-wide and telephoto devices on both sides before
requesting permission. **Permission first** skips that first scan. Both scan again after
authorization. The B and F signs show availability in that order. Missing optional lenses
fall back to wide on the selected side. A denial stops setup. Start again after a grant.

**BGRA** and **NV12** request Photo with 1080p fallback, add a photo output first and
take one unsaved still at the largest advertised dimensions. **VGA B** and **VGA N** are
640×480 video-only controls. The sample delegate checks timestamps, keeps frames spaced
at least 1/24 second apart and constructs a CIImage for each kept buffer. The display
includes row stride, brightness, received and kept counts, invalid timestamps, CI errors
and the photo result. Tap the preview to request focus and exposure. Stop before
changing modes. The probe stops on entering the background.

Record the lens, format, frame count and whether the preview tracks movement
for 30 seconds. A rising count with a black view means the app received buffers.
Point at a well-lit scene and move the camera. A changing brightness range
with a black preview suggests a rendering issue. Constant values near 0 or
16 may indicate black input. Check Android's global camera privacy switch
and app permission. The sampled brightness is displayed locally only. Zero
frames calls for checking camera setup, permissions and stream delivery.
Compare with the stock Camera and [troubleshoot the bridge](../guest/camera/README.md).
Never include private photos or unreviewed logs in a report.

## SwiftUI developer probe

Use `DevProbe.ipa` to check the same guest and graphics settings as your own
build. Each check runs separately, so you can tell which one stopped responding.
The test uses local resources and needs no Apple account or external service.

1. Type in the text field, scroll the list and tap several times. Go to the
   guest Home Screen and return. The return count should increase. Close the
   app and launch it again to check that the launch count persisted.
2. Run the storage check. A Swift task replaces a Unicode file atomically and
   verifies a local SQLite transaction, then removes the temporary directory.
   Separately save and fetch an in-memory Core Data record. Check the Keychain
   marker, close and reopen the app, then check for **Existing marker read**.
   This leaves one nonsecret local test value. Record a failed operation and
   status code separately. It does not test iCloud or Apple sign-in.
3. Run the Metal check with shader compilation disabled and enabled. A render
   pass clears a private texture or draws a triangle and a blit copies
   it into a shared buffer. The test compares all 4,096 pixels. This exercises
   command completion and readback. It does not certify complex app shaders.
4. Load the local WebKit page and check for **Local page · 42**. A process exit
   or JavaScript error is separate from a failed internet connection.
5. Measure five seconds in the foreground. Record the callback rate and the
   95th percentile and maximum gap at 60 Hz, then repeat at 120 Hz. These
   numbers reflect delivery of display link callbacks to this app. Use panel
   metrics separately for actual presentation on the Android display.

### Repeating tests with your own builds

Use the same fixture and record the first launch separately from three warm
launches. Start on a cool device. Repeat after a sustained workload, rotation,
background and return, and a Wi-Fi to mobile data switch. Keep normal Android
thermal and privacy controls enabled. Record requested and observed rates
separately. Compare panel frame gaps, guest display link gaps and memory
pressure events with the action that triggered them.

| Workload | What to verify |
| --- | --- |
| UIKit, SwiftUI, Flutter and React Native | First interactive screen, keyboard, Unicode editing, multi-touch, deep link and navigation after resume |
| Unity and Metal | Cold shader compilation, warm scene load, correct pixels and sustained frame pacing |
| WebKit and networking | Local page first, then a developer-controlled HTTPS endpoint, redirect, offline error and recovery |
| Audio, camera and video | Permission denial and regrant, microphone playback, interrupted recording, both cameras and a known H.264 clip |
| Storage and extensions | Save before update, reopen after update, local Keychain access, app-group document and extension launch where supported |

These are device checks. An APK build, a passed preflight or an app icon on
the Home Screen cannot establish compatibility with a framework or service.

### Running the Swift guest checks without an iPhone

The Test workflow builds `tests/guest/swiftapp.swift` as plain ARM64 with the
iPhone SDK and runs it with ikernel on ARM64 Linux. It exercises Swift actor
isolation, task groups and timers, Foundation file replacement, JSON, binary
property lists, SQLite commit and rollback across a reopen, and an ImageIO PNG
round trip through Core Graphics. On a prepared development installation,
run `IDROID_TARGET=app scripts/test-guest.sh --no-host swiftapp` after
`scripts/build-guest.sh` on a Mac. See [development](development.md) for setup.
This runs as a guest command. Use the separate DevProbe app to test a real
Home Screen launch, the scene lifecycle, Metal, WebKit and touch.

### Checking the Android Apps menu without a phone

Build the current checkout with `scripts/build-apk.sh` first. Then run
`scripts/test-phone-ui.sh` on Linux with JDK 21, Maven 3.9, unzip and the
same Android SDK 37. Allow about 1.5 GB for the initial Maven downloads
and their copies under `build/phone-ui`. These dependencies are test-only.

Robolectric runs the compiled app code and resources on Android 16 and 17.
The tests open the Apps dialogs, cancel requests during boot, check
the service consent text and simulate sharing and opening GarageBand and
TestFlight links from Android. They reject mixed links and attachments,
check one-time review and verify that opening the public catalog sends
only the root URL to Android. A request arriving before focus, resume
or expansion from picture-in-picture must open once. The simulated guest never receives
a command. No Apple Account or guest files are needed.

The same script runs the Android 16 and 17 camera options checks with
simulated Camera2 formats, display sizes and memory pressure. It does
not access a camera. See [the S23 Ultra profile](s23-validation.md#camera-recovery).

### Checking compressed IPAs on Android

Run the decoder test with an Android emulator selected in ADB. Use JDK 21,
Android SDK 37, Build Tools 37.0.0 and a 64-bit image with `dalvikvm64`.
Set `ANDROID_HOME` to your SDK and use your emulator serial below.

```sh
ANDROID_SERIAL=emulator-5554 scripts/test-ipa-art.sh
```

The script builds a temporary DEX archive and runs it in the Android
runtime. It checks compressed entries across short reads, repeated closes,
corruption, an empty entry and reuse with an independent stream open.
It removes its test files and leaves the installed APK and guest alone.
The desktop JVM and Android handle the lifetime of an inflater passed to
`InflaterInputStream` differently. Run both tests after changing extraction.

The manual **APK** workflow's **apple_network** option uses its own
test package on a fresh Android 16 emulator. It checks the panel's IPv4
default route, generation and DNS file. The ARM64 kernel resolver reads
Android's DNS replies. Android requests the named service via TLS SNI
and checks the certificate and hostname using the returned addresses.
The destinations are
account.apple.com, appleid.cdn-apple.com, idmsa.apple.com,
gsa.apple.com, apps.apple.com, itunes.apple.com,
amp-api-edge.apps.apple.com and testflight.apple.com. There is no HTTP
request, account session, camera permission or guest installation in
this test. The report includes address families and handshake status.
If a handshake fails it compares Android's own resolver with the same
certificate and hostname checks. If both paths are tried for
gsa.apple.com, the runner also checks the hostname with its own
system trust store. The report uses fixed failure categories and
omits server and exception text. A successful comparison cannot turn
the failed check into a pass.
It cannot establish that the native store can load a page or sign in.

The separate **apple_catalog** option runs the APK’s public catalog
client in the emulator. It checks the US iPhone Top Free and Top Paid
charts and searches for TestFlight and GarageBand. The Apple developer
name, app name and numeric ID must match both search results. Every
listing must produce a product command. This test sends the two fixed
queries and the two product IDs to itunes.apple.com and reads the two public charts from
rss.marketingtools.apple.com. It never sends commands to a guest.
The offline dialog tests cover region selection, review and cancellation.

For a manual check, long-press S23 Lab and choose **Find apps** or
**App Store listings**. Check that the guest stays stopped. The catalog
is also available on the floating panel and in **Settings → Apps**.
Verify the two-letter storefront code and select a chart
or search for an app. Open a result, check the app and developer,
and choose **Open in iOS**. Check the listing and price again there.
On Android the app keeps the results only for the open dialog. It
requests no artwork or previews. The
[public search service](https://performance-partners.apple.com/search-api)
limits searches to approximately 20 calls per minute. S23 Lab waits
at least three seconds between search and lookup requests.

For a full Android pass, select **android_session** when running **APK**
manually. The optional step boots a clean Android 16 x86-64 emulator at
1440 × 3088 and 640 dpi. Before checking setup it installs the current
sources at version code 1, writes a private marker and installs the
normal APK with the same signing key. The version code must increase
and both the app UID and file inode must survive. This checks Android
package replacement without a firmware download. It cannot test a data
migration from an earlier revision. The guide visits QHD+, HD+ and FHD+,
finishing at 1080 × 2316 and 480 dpi for the runtime checks.

The job runs the decoder check and a test-only
package built with the APK's DEX files and Android resources. The package
has no network permission. It reads the guest commands back from a private
pipe and stages the unencrypted fixtures through a local file, an asset
slice and a streaming document provider. It also sends a short stream and
a complete stream that ends with a provider error. Neither may publish an app.
On ARM64-capable images, the installer tests use the panel library from
the signed APK. The camera test compares JPEG conversion with a full-size
Android Canvas reference across eight EXIF orientations and four display
rotations. It uses a generated pattern and needs no camera permission.
The manual APK job also boots the emulator with software patterns for
both lenses. Only on that fresh CI emulator, the build declares and grants
camera permission to the disposable instrumentation package. It runs the
production CameraLink in a foreground activity. It reads both cameras'
preview and photo bytes over the private socket and checks timestamps,
pause and resume, and a second shutter request while the camera reopens.
No frames are saved. The camera setting in the production APK is untouched.
The same foreground test activity then checks AudioTrack volume handling,
end-of-stream and idle draining of silent stereo PCM at 16 and 32 bits.
It reconnects one AudioLink worker across changes to **Music recording**,
checking that the counters persist within a mode and clear on return to
**System audio effects**. The test package has no microphone permission.
The music-mode test feeds a 1,024-frame block in each sample format and
a short block split across writes. It checks leading silence and drain.
The emulator has no audible output. This exercises software buffering and
does not measure acoustic latency.
On the ARM64-capable CI image the test then sends two generated FHD+
hardware buffers to the production display listener. It checks four
SurfaceView lifetimes, including two removals during a pending frame.
Both images must be released each time, and the next layer must report
a freshly presented frame. This exercises Android's compositor with a
test producer. It does not cover iOS or Adreno GPU commands.
If the emulator advertises ARM64 translation, the workflow also launches
the built APK, checks the iPhone 14 row and Start button at three display
sizes and opens the processor and kernel report. The report describes
the emulator. No firmware is downloaded or started by this step.

To run just that package locally, prepare `build/apk` and the three
fixtures in `build/sideload` or point `PROBE_DIR` at their directory.
On a Linux x86-64 host with `ANDROID_NDK` set, run
`ANDROID_SERIAL=emulator-5554 scripts/test-android-panel.sh` against
a disposable emulator. The script removes its own test package on exit.
Use `--build-only` to check compilation without installing anything.

### Running an iPhone session on ARM64 Linux

In **Actions → Test → Run workflow**, select **iphone_session**. The job
starts a disposable iPhone guest at 1080 × 2316, opens Settings, App Store
and Safari, and installs the two unencrypted fixtures. Their archives pass
through the Android extractor and the normal iOS inbox. The guest test
build adds fixed launch targets for the probes. Only this build recognizes
the test commands.

Read the results in **Boot a disposable iPhone and check Apple apps and a
sideload**. A foreground process, a visible page and a successful StoreKit
lookup are separate results. The check uses no accounts. It can navigate
from signed-out Settings to manual sign-in, scroll an identified feature list
and continue past a recognized informational welcome page. If the store tabs
load underneath the What's New sheet, two readings must agree on its
informational title before the test tries dragging it down. It never enters
text, accepts terms or makes a payment. The screen check reports only
known markers. If Safari exits during its first public account creation
launch, the test records the failure and retries once with no text entry.
It retains the failure even if the second launch recovers.
By default the TestFlight and GarageBand checks request
public product pages only.

The disposable helper checks whether configd selected the guest's en0
service as primary for IPv4 or IPv6. It tests TLS to itunes.apple.com,
amp-api-edge.apps.apple.com, is1-ssl.mzstatic.com and
apptrailers.itunes.apple.com, the listing and web catalog destinations.
No application bytes are sent on those four connections. A successful
handshake cannot establish that the native store loaded. Android keeps
the separate, opt-in service check described below.

Select **ipa_lifecycle** with **iphone_session** for a clean launch, a
relaunch without reinstalling, and an update. The extra reboot keeps
the same guest storage. LaunchProbe must display build 1 twice and build
2 after the update, load its embedded library and accept two taps per
launch, one after 30 seconds. Before each tap the checker verifies the
full-screen test button's colour, the foreground process and the current
tap count. It never retries a tap. It requires all three entries in one
LaunchTrials.json. The first launch alone presents StoreKit.

These three launches play the same test signal over the private audio
socket. The first uses default playback, the second asks for Apple's
[measurement mode](https://developer.apple.com/documentation/avfaudio/avaudiosession/mode-swift.struct/measurement)
to reduce processing and the third also requests a 256-frame period
at 48 kHz before activation and two output channels if supported.
Apple [recommends](https://developer.apple.com/library/archive/qa/qa1631/_index.html)
reading the actual buffer after activation. The result of the request
alone cannot establish latency. Each trial records its own active mode, channel count,
request outcome, volume, sample rate, buffer size and iOS output latency
estimate. The latency estimate excludes the Android playback path.
The calibration compares the right channel to an inverted copy of the
left at half amplitude, reporting relative gain and phase errors at 997 Hz.
An irregular cycle differs from the expected crossing period by more
than three samples. A silent interval requires at least 96 consecutive
frames (2 ms) within one 16-bit step of zero in both channels, between
the first and last loud samples. The test reports the longest such interval.
Check the independent tones on the host as well as
the channel count reported by iOS. A low-level report includes the
left channel peak when the entire recording on that channel stayed at or
below −40 dBFS. The test then uses a −60 dBFS threshold to measure
the timing separately. This does not count as a normal-level pass.
The audio test does not use a
microphone or change playback policy in any other app.

To isolate speaker processing, select **audio_line** with **iphone_session**
and **ipa_lifecycle**. The comparison builds a separate driver for this
disposable guest. It describes the stereo socket as a virtual line output
through Core Audio's [transport](https://developer.apple.com/documentation/coreaudio/kaudiodevicetransporttypevirtual)
and [stream terminal](https://developer.apple.com/documentation/coreaudio/kaudiostreamterminaltypeline)
properties. The sample format, test signals, volume and clock stay the
same. Compare the port reported by AVAudioSession and the captured stereo
levels on all three launches. This driver never goes into the APK.

The same option installs GroupProbe and verifies that its share extension
is present. It checks the containing app's private preferences, group
file and shared preferences across relaunch and update. IsolationProbe
must not obtain the group's container URL. GroupProbe goes to the
background before the test stops the guest. Only a fixed result marker
from each app is read. This test does not open the share sheet. Use the
[extension test](#group-container-and-share-extension) for that step.
These extra launches finish before any optional free app request.

Select **verify_store** together with **iphone_session** to test storefront
browsing and explicitly request Apple's free TestFlight app in the disposable
guest. This manual option never runs on a push. The test requires two
different category pages with loaded content. On the product page it checks
the US catalog for Apple Inc., the TestFlight bundle, item 899247664 and a
zero price. Two screen reads must agree on the Get button before one tap.
With **iphone_gpu**, the second boot uses the hardware graphics default
for Reduce Transparency. The observer distinguishes tab names inside a
feature description from an aligned navigation bar and requires two
matching readings before pressing an informational Continue button.
If both readings still show the introductory feature list after checking
the listing, the test can reboot at the widest supported S23 Ultra layout
(520 × 1116 points at 2×). This extra check runs only if browsing failed
and no Get request was sent. It preserves the standard layout's result.
The test stops at sign-in, approval or payment. For a successful installation
it requires iOS registration followed by a TestFlight foreground launch.
An unverified step fails this optional check. No App Store account or
download is exported from the runner.

For a separate test of first launch at 720 × 1544, enable
**store_compositor** along with **iphone_session**, **iphone_gpu** and
**verify_store**. Leave **camera_probe** and **ipa_lifecycle** off. Select
**store_fhd** for 1080 × 2316 instead. Both run at 360 × 772 points and
open the native App Store first on a fresh root, allowing up to 25 seconds
for the first network update and the public content checks. On this disposable guest
alone, the test can choose **Turn Off Personalized Ads** or **Turn Off
Personalized Recommendations** once. Two independent reads of the
unchanged page must agree on the complete, separate opt-out label.
It stops on an unrecognized choice. The test requests Vulkan
composition with the APK's vibrancy clamp and reads the resulting frames
back through the panel link. It uses the same browsing and free TestFlight
checks. The observer waits through slow launch and category transitions.
If the introductory Continue button stays in place for at least 15
seconds, the test can try that informational step once more. The same
title and button must still be present in two readings on an unchanged
frame, with no other prompts, prices or interactive text.
It can tap Retry once on an otherwise empty catalog with a connection
error, after two matching screen reads. If the error persists, it can
try another public category once. If that also fails, it can select
Search once on a confirmed five-tab bar without entering any text.
Neither switching tabs nor a Search screen counts as a loaded category.
It never retries authentication or a download. It can still check the
TestFlight link when the public catalog fails. If the region-neutral
link opens the same confirmed connection error, the test tries
[Apple's US TestFlight link](https://apps.apple.com/us/app/testflight/id899247664)
from Home. It never taps a website. Both paths lead to the same single
Get check in the native store. If the store still shows
only the same connection error and no Get was sent, it requests the
account shortcut and observes the result without interacting with it.
The session counts known store error categories from a
temporary trace of the App Store and three store services. The trace
stays in the disposable runner's temporary directory. Only fixed names,
short numeric error codes for known domains and counts go to the
workflow output. The report also groups socket errors by Darwin system
call and error name. Pending connections are ordinary nonblocking calls.
Even a successful call could be local. Unsupported socket options and
network policy requests are grouped by known operation names. It also
counts the socket errors read by each of those programs. For TCP sockets
with data it samples the kernel's sent and received byte counters when
an app queries the connection or closes the descriptor. The buckets are
0–1, 2–8,191 and 8,192 or more bytes. These counts include protocol
overhead, can describe the same connection more than once and do not
identify the remote server, an HTTP status or a completed transaction.
Long-lived connections may have no samples. The trace also
reports calls that returned an unsupported operation, invalid argument
or unavailable device, using the kernel's checked-in syscall names.
Process information errors include the known operation and, where
applicable, the type of process or descriptor information requested.
For the observed Apple Media Services errors, it counts references to
topics such as storefront, configuration, account and network on the
same line. The test discards thread numbers, identifiers, addresses and
option values. A syscall error can be a routine feature check.
The disposable DNS-SD service separately counts completed queries by
client group, destination category and answer family. It writes only
those three fixed indexes. Other processes may use a cached answer,
POSIX name resolution or a network helper, so an empty count alone
cannot establish that an app made no requests. The Android APK
contains no DNS-SD observer.
The report separates boot, the first store launch, catalog navigation,
the product link and the optional comparison. An error during one step
may still come from a background service. The test excludes incomplete
records at each boundary.
After a successful initial load, the test
selects at most one more category and taps Get at most once.

For failed lookups, the test checks the service name against the firmware's
original and prepared launchd tables. An omitted endpoint existed in the
original table and is missing in the prepared one. A registered endpoint
can still fail at runtime. The report uses a fixed list of job categories,
and reports unknown services as other. It counts mentions of each service
in interrupted or invalidated XPC connections, Apple Media Services errors
and missing-device errors separately. A mention can refer to a client or
a server. It does not establish why the operation failed.

The full S23 Lab APK includes the same optional App Finder IPA as the
**app-finder** artifact. The APK workflow compares them byte for byte.
**Settings → Apps → App Finder for iOS** requires an installed phone and
confirmation. It submits the package to the existing IPA worker, which
reads the archive at its offset in the APK, checks the app and records
the result in the regular install history. The worker does not download
anything. To test the standalone IPA, share it from Android Files instead.
Only App Finder's chart, search, artwork and product actions need a network.
Open a chart item and check the price, size and minimum iOS version against
the listing for that region. A chart selection requests a single product
from Apple's lookup API. A response for a different country or item, an
empty result and duplicate results are rejected. **Try Again** retries
the details without reloading the chart. Search results use their own
metadata without an additional lookup.

For the optional **app_finder** comparison choose **iphone_session** and
**iphone_gpu** only. The guest installs the uninstrumented App Finder
IPA through the normal Android staging code and the iOS inbox. Each of
the two charts must show at least three names from Apple's current US
feed. The check uses Quick Searches to look up TestFlight and verify
the details screen. It sends no input on that screen. This measures
in-guest access to public listings independently of the App Store.

The **app_finder_native** comparison checks the free US TestFlight
listing first, then selects **Open in App Store** inside App Finder.
It checks that the iOS App Store reaches the foreground and looks for
Apple’s TestFlight product page. A successful handoff can still lead
to an introduction or error. The check requires the product page to
pass and sends no input to the App Store.

The separate **app_finder_sheet** run also checks Apple's public US price
and publisher for TestFlight. After the same browsing checks, it selects
**Preview with StoreKit** on the TestFlight details screen. The guest
reads the next page without touching it. A loading callback or welcome
screen is insufficient to verify the product. This check does not
request a download.

Use **app_finder_web** with the same options to open **Web**. The test
requires the iPhone Catalog heading and all three sections before opening
Today. After that it only reads the Safari sheet. It checks the Apple
domain, Today and a matching phrase from the public US page. These checks
never interact with a web page or sign in.

For a separate web check, select **web_catalog** under **session_comparison**
with **iphone_session** and leave **verify_store** and **store_compositor**
off. After reboot the test opens two fixed HTTPS searches on Apple's US
iPhone catalog. It checks for TestFlight and GarageBand titles and subtitles
in Safari and reports redirects to the App Store separately. It sends no
input to either page. A visible web result does not verify the native
catalog, Get button or installation.

Use **store_after_reboot** under **session_comparison** with
**store_compositor** to check whether first-boot work interferes with
opening the store. The first boot checks system services and the network,
then shuts down without launching the App Store or installing test apps.
The second boot uses the same Data volume, display and service policy.
Only that boot can perform the single free TestFlight check.

Use **store_search** with **store_compositor** to launch the App Store
from [Apple's TestFlight search link](https://apps.apple.com/us/iphone/search?term=TestFlight)
on a fresh guest. The comparison requires the native app in front
and a new frame. It checks for the query, a separate result with the
TestFlight subtitle and the Search tab in two readings. It never taps
a result. If a TestFlight heading remains above an empty connection
error, two matching reads of all five tabs allow one visit to Today.
A match counts separately from category browsing and the
free app check, which still requires a verified product page.

Use **store_apps** for the same first launch via Apple's
[Apps category](https://apps.apple.com/us/iphone/apps). A browser
redirect or an empty tab is insufficient. The test still requires
content and navigation between two categories. Use **store_product**
for Apple's US TestFlight product link. Opening the URL alone does not count as a
download. **store_iphone14** instead starts from the icon at 390 × 844
points with 3× backing, matching the Android iPhone 14 display preset.
This comparison takes precedence over **store_fhd**. Neither option
changes the device model, the guest's account or its authorization.

**store_settings** follows the same product link after opening manual
sign-in in Settings. Two readings must confirm the empty identifier
form. The test enters no data and returns Home before opening the
App Store. **store_product_job** follows the same link on a fresh guest
with the original on-demand service described under **stock_store_job**
below. **store_product_firmware** keeps the same service’s original
startup events and keep-alive policy too. Check the two service runs
against **store_product** on the same revision. These choices affect
only the fresh test guest. They preserve the firmware’s device
requirements and access controls.

On these product runs the temporary trace includes the four store
processes, nsurlsessiond, storekitd, akd, appleaccountd and jetpackassetd.
The additional `--log services` flag groups hardware queries by result.
For a property lookup it records the starting branch. For an unresolved
path under IOResources it checks whether the first child’s name or
class exists anywhere on the service plane. A match elsewhere leaves
the original request unchanged.
An absent property can be an optional capability check. No hardware
value, identifier, dictionary or property name appears in the report.
For TCP samples on port 443 the kernel compares the peer to the last
512 DNS answers from the guest resolver within 60 seconds. The table
lives only in the test boot's memory. A match describes a DNS group.
Shared addresses, proxies, caching and connection reuse limit what it
can establish. No match is reported as “unmatched” and a match across
multiple groups as “shared”. The comparison makes no extra connections
and never examines TLS records or HTTP messages. A TCP sample cannot
establish that a particular request succeeded. The Android app does
not enable this trace.

Use **store_quiet** with **store_compositor** to compare an ordinary
first launch without syscall logging, developer activity output or
GPU frame tracing. The guest still checks the network, observes the UI
and applies the same input restrictions. If the introduction appears
to contain “could not”, the observer reports whether the two words
share a line and rechecks it independently. A partial read never clears
an error or authorizes an action.

Use **store_after_storekit** with **store_compositor** to run DevProbe
before opening the App Store on a fresh guest. This compares the payment
queue and StoreKit 2 in one process, returns to Home and then runs the
same App Store checks. DevProbe also runs its normal graphics, network
and local app tests. The comparison alone cannot isolate a timing effect
from a change in storefront availability. Combining **store_after_storekit**
with **store_sheet** also asks DevProbe to present Apple's TestFlight
product controller before the first App Store launch. The runner checks
the screen without tapping it, returns to Home and then tests the native
store. LaunchProbe checks the same product in another process only if
the native store shows a confirmed connection error without a Get request.
The transfer and recommendation comparisons skip this early sheet.

Use **store_transfer** to add a foreground and a background
URLSession download before the native launch. The disposable DevProbe
requests the same public US TestFlight JSON record twice, once per
session. It checks for HTTP 200 at the original URL, a readable
temporary file of at most 64 KiB and one matching free TestFlight
record. The test reports only fixed flags and leaves temporary file
cleanup to iOS. These checks exercise file delivery in an app. The App
Store still has to load categories, offer Get, register and launch
TestFlight independently.

Use **store_overlay** with **store_compositor** to add Apple's
[StoreKit recommendation](https://developer.apple.com/documentation/storekit/skoverlay)
to the same prelaunch check. Once both storefront APIs return a region,
DevProbe requests a dismissible TestFlight card for its active scene.
The test records the presentation callback separately from two screen
reads of the bottom card. It sends no input to the card. It returns
Home and checks native App Store browsing and installation separately.
Only the session build of DevProbe contains the recommendation.

Select **store_sheet** with **store_compositor** to compare StoreKit
after a persistent connection error. This takes the place of the account
shortcut check. The comparison runs only if no Get was sent and two
screen readings confirm the offline catalog or the same error in the
body of What's New. For the latter the runner also requires independent
confirmation of that line. It leaves the page untouched and checks for
Home before opening the fixtures. A confirmed error on an unchanged
introduction for at least 15 seconds can end the wait early. This never
enables a tap. The observer allows up to 20 seconds for Home and reports
whether the display changed if the transition times out.
DevProbe checks whether
the legacy payment queue has a storefront before and after the StoreKit 2
query and three seconds later. It records only availability. When both
StoreKit 2 and the settled queue have a storefront, the runner asks the
foreground DevProbe to load the public TestFlight page in that same
process. DevProbe never requests a second sheet after the store launch.
LaunchProbe then requests the same product in a separate process. Both
use Apple's [product controller](https://developer.apple.com/documentation/storekit/skstoreproductviewcontroller).
The test observes each sheet without touching its controls. A sheet
cannot count toward the native browsing or installation results.

With **store_compositor**, choose **commcenter**, **adprivacyd**,
**networkserviceproxy** or **symptomsd** under **session_comparison**
to compare the unmodified cellular, ad privacy or network services on
demand. Each run restores just that service's original variants on the
fresh test root. These comparisons leave the hardware requirements,
permissions and user choices intact. The runner has no cellular modem.

Selecting **stock_store_job** under **session_comparison** with **store_compositor** runs a separate
comparison on a fresh, stopped iPhone. It restores the original Apple
FairPlay service for on-demand requests, leaving its hardware requirements
and permissions in place. The test verifies the change against the
firmware before booting. Without the Apple Secure Enclave, synchronous
requests may stall locationd and other apps. The comparison runs only
in the manual guest test. No production firmware policy changes.

The **ethernet** comparison publishes the runner's IPv4 source, subnet
mask, default route, Ethernet interface type and system IPv4 nameservers
in the Android panel format for the duration of each boot. The live
publisher lock disables the standalone resolver fallback, so the test
must also copy the runner's own DNS settings. It fails if there is no
matching active Ethernet route or IPv4 nameserver.
It never prints network addresses. The **standard** session publishes
no Android route file.

The log counts swap, present and error events in the first 16 MiB
of the temporary graphics log. This run omits the regular sideload and
additional boot tests. Linux software Vulkan can help diagnose a missing button but
does not measure Adreno performance.

The SwiftUI probe also checks UIKit resolution of synthetic images at
two scales from a compiled asset catalog. It loads a separate loose PNG
and checks that a missing resource returns nil. These results only cover
the test bundle. A failed lookup in a trace can be a normal fallback.
The test also starts a second session on the same root at the standard iPhone
14 size, reopens DevProbe without installing it again and checks that the
launch count and an app-local Keychain test item survived the restart. It
also looks for the account registration link above or below the two sign-in choices.
Two independent label checks must agree on the same unchanging page
before the test opens the link. A low-confidence question also needs an
exact, high-confidence match when read in isolation. The test then
observes the next page for up to 30 seconds, without pressing another
button. It reports a form or error only after two matching readings.
It never enters information, selects an age or submits a form.
Both boots check which IP families and DNS settings configd has received.
They also test libc's getaddrinfo for account.apple.com, apps.apple.com,
gsa.apple.com and testflight.apple.com separately from Network.framework.
No Apple Account credentials or user data are involved.

The disposable DevProbe also creates a local test project with a property
list and 16 short stereo CAF files. Each file has a different impulse
position. The app uses NSFileCoordinator and reads the project back with
AVAudioFile on the first launch and again after reboot. It also mixes
all 16 tracks in an offline AVAudioEngine, exports a temporary stereo
CAF, and checks every sample on both channels. The first pass uses
256-frame blocks. After reboot it changes the gain of every second
track and renders 1,024 frames at a time. A short last block is part
of both checks. This exercises audio editing without an audio device.

Once the offline mix passes, the host requests a separate instrument
test. DevProbe loads the first impulse file into AVAudioUnitSampler,
renders a silent block and sends a single MIDI event. The test expects
a finite response on both channels within 200 ms of rendered audio.
The host reads only three success flags. No bank, song, microphone or
speaker is involved. This measures one iOS instrument API and cannot
establish GarageBand compatibility.

The app opens a system
document picker on its audio folder and the session launches Files
separately. After reboot it also asks UIDocumentBrowserViewController to
reveal the first audio track in place, without importing a copy. A successful
read, a presented picker, a matching location and a visible track list
are independent results. If browsing stalls, check the service exit counts
for DocumentManager, PhotosFileProvider and fileproviderd. A single exit
can be normal when leaving a picker. These checks use no GarageBand files,
account data, microphone input or selected user documents.

Selecting **iphone_gpu** as well builds the phone's Metal bundle and a native
Linux GPU host using the pinned patch series. Mesa's software Vulkan driver
serves `cameracaptured`, `DevRunner`, `Preferences`, `AppStore` and `Camera`.
The rest of the session keeps the CPU compositor. The session uses the
panel's settings for Core Animation on the CPU and RenderBox in apps-only
mode. Home transitions therefore use synchronous layers. This does not
test full Adreno compositor acceleration. The Metal check requires
two complete 64 × 64 pixel readbacks,
one after a clear and one after compiling a shader and drawing a triangle.
AVFoundation must find all three simulated cameras without capturing media.

To check the same guest with the entire screen composed by Vulkan,
select **system_gpu** under **session_comparison** with **iphone_session**
and **iphone_gpu**. This includes the public web catalog check. Leave
**verify_store** and **store_compositor** off. This restores system
transparency, enables the GPU for Safari and the system compositor,
and keeps the normal Settings and sign-up checks on both display sizes.
It never requests a download. This session can take longer on software
Vulkan than the default apps-only configuration.

To test video delivery, also select **camera_probe**. This matches Android's
apps mode, giving the media services and applications access to Vulkan
while backboardd continues to use CPU composition. The test advertises
one 1920 × 1080 stream at 30 fps per lens, matching the S23 Ultra's
default single-stream path when the camera supports this size. The
other sessions retain the larger still sizes for discovery tests.
The session runs the app, storage and audio checks first so an unreadable
camera prompt cannot cover those apps. It then installs a separate
CameraProbe IPA through the normal inbox and opens its VGA
video mode. Only on that fresh ARM64 Linux guest with the software pattern
socket connected, the test can allow CameraProbe's camera request. Two
independent readings must identify the fixture, its exact usage text and
the same button. No audio or physical camera is involved. The test
reports the permission result, session state, a five-frame check of pixel
dimensions and timestamps, and the number of synthetic frames sent.
In this disposable build the fixture also observes capture errors,
interruptions and start notifications. It records only status flags
and numeric error codes. It starts before Apple's Camera app. A temporary
capture service trace is reduced to counts of fixed diagnostic labels.
If the authorized foreground session fails with AVFoundation −11800 and
OSStatus −12787 without sending any frames, the test removes its preview
layer and tries the same data output once. It skips this comparison on
interruption or after backgrounding. The first result still determines
whether the capture test passed.

To compare against the full sensor size, select **camera_1080p** under
**session_comparison** with **iphone_session**, **iphone_gpu** and
**camera_probe**. This sends the same NV12 pattern at 1920 × 1080, requests
the matching capture preset, checks the active format and requires
1920 × 1080 video buffers. The default check continues to use a VGA
source and preset. Both modes keep the same synthetic permission guard.
Choose **camera_lenses** for the same full HD test with synthetic
calibration. It adds the four optional values that CameraLink can read
from Camera2 for each lens, including the effective pixel size at the
selected resolution. The values are test data. Choose **camera_s23** to
have Java compute the same fallback optical fields as the S23 Ultra
app when Camera2 gives only the resolution. It omits an autofocus
override. Both comparisons use simulated images. See the
[lens estimates](../guest/camera/README.md#lens-information-on-the-galaxy-s23-ultra).

With the same options, **camera_s23_front** and **camera_s23_ultrawide**
require both the chosen AVFoundation lens and five frames sent to that
specific lens. A fallback to the back wide lens fails these checks.
**camera_s23_photo** adds one still request on the simulated back wide
lens. The software camera receives the shutter over the existing control
socket and returns a tagged 1920 × 1080 pattern. CameraProbe checks
processing, encoding, dimensions and the four decoded colour tiles in
memory. It writes only success flags and known error codes. No picture
is saved. The other modes leave synthetic still responses disabled.

The test provider reports when iOS first queries the device clock,
stream list, formats and controls, and when it configures a stream.
The comparison also checks whether these markers appeared before the
app requested access, whether the provider had lens data and whether
it received unsupported queries or a frame rate setting.
Each marker carries a single bit. No stream properties are recorded.
The synthetic NV12 source listens on CameraLink's socket from boot. The
session opens Camera and counts lens connections, complete frame writes
and the two phases of a changing four-tile pattern in the viewfinder
separately. If the pattern is missing, check the first-launch and permission
markers. For Apple's Camera app the test never taps the shutter or
a permission prompt. It briefly holds the generated pattern steady
while checking for the optional Photographic Styles page. Two reads
of the same frame must confirm both the page and **Set Up Later**
before the test can defer setup. A stream may already be running
behind the page. Both pattern phases must appear after the tap.
This isolates the guest graphics and camera services from Android's native
window, physical Camera2 sensors and Adreno driver. Measure frame pacing,
thermals and capture latency on the phone separately.

The disposable session compares the output selected by AVAudioSession,
the app mixer tap and two test tones at the speaker socket. It uses no
microphone. It cannot measure latency through Android or a USB adapter.

## Comparing real applications

Use the same cohort on both revisions. Include UIKit, SwiftUI, Flutter, React Native,
Unity, WebKit, Metal, an app with extensions, and the original failing builds.
Record three cold trials per build and repeat after an update. Track each stage
independently, including rejected packages. Count a working launch only after a
visible first screen, interaction and continued responsiveness. Compare results per
app before calculating any overall rate. This fixture cannot measure third-party
compatibility on its own.

## Galaxy S23 Ultra release plan

**Status** · Experimental. Use the following checks before declaring a particular
set of apps supported. A clean installation alone says nothing about whether an
app can launch or stay responsive.

### 1. Check each developer build

Export an unencrypted **iOS device** build with ARM64 code. Use the same bundle
identifier and increment the build number for an update. Keep Xcode's complete
app directory, including embedded frameworks, resource bundles, symbolic links
and any `.debug.dylib` beside the main executable. Check Debug and Release separately.

Run these commands from the repository root. The first command only reads the IPA.

```sh
python3 scripts/ipa-preflight.py MyApp.ipa
python3 -m unittest discover -s tests/host -p 'test_ipa*.py'
```

On Linux, set `ANDROID_NDK` to the NDK 29 directory to include the linked ARM64
fixtures. The desktop checker inspects ZIP members. The guest installer checks
the actual staged files before replacing an app. Both follow required loads,
re-exports and upward loads through local run paths and symlinks, including
dependencies of dependencies. A message such as `Runner.debug.dylib → Shared`
identifies the importing image and the library to check in the app target's
**Embed Frameworks** phase. Check the library's device platform and deployment
target too. Run paths that may resolve externally, optional imports and libraries
loaded at runtime still need a launch test. Symbol availability and OS service
behavior are outside these checks.

### 2. Qualify the phone and renderer

Use a full build from the repository's APK workflow or [build all components](building.md)
including the guest installer and GPU bundle. A Linux-only debug build can pass
APK signing checks while missing those components. Keep an existing guest intact.
Use a separate test installation for fresh-root and interrupted-update trials.

| Setting | Starting point | What to verify |
| --- | --- | --- |
| Android | Complete the child-process and background-running steps in setup | Record model, RAM, One UI, Android build, power saving and screen mode. |
| GPU driver | Auto, Turnip Safe (No UBWC) | Confirm the actual selection in `gpu-host.log`. Check transitions, scrolling, camera, a Metal view and a WebKit view. |
| Interface size and rendering quality | Auto width and 3× | At FHD+ expect 1080×2316 at 360 points. At WQHD+ expect 1170×2508 at 390 points. Check edges, taps and rotation. |
| Refresh | Start with 60 Hz, then repeat at the panel's adaptive rate | Compare time to first response, frame times and heat over a 30-minute session. |

The automatic default uses Auto on 1080-wide phone panels that fit 360 points
at 3× exactly. Saved choices take precedence. On the S23 Ultra at FHD+ this
changes the default from 2,962,440 to 2,501,280 pixels per frame (15.6% fewer).
This is a geometry calculation. Measure frame rate, memory use and battery life
on the actual phone. See [Adreno 740 driver evidence](gpu/adreno-740-turnip.md).

Set Samsung **Motion smoothness** to **Adaptive**. With hardware rendering,
try **120 Hz** and **Auto** separately in iDroid's Display settings. Restart
the guest after each change. On Android 13 and later, an eligible 120 Hz boot
uses Android frame deadlines and short boosts for SpringBoard input. Check
delivered frames and the 95th percentile gap between them during the same
scrolling sequence. A refresh request alone cannot establish 120 FPS.

- In the diagnostics report, compare changes in **Display fences** over
  the same scroll. Intervals under 12.5 ms are consistent with 120 Hz,
  those from 12.5 to 20.83 ms with 60 Hz. Longer intervals also include
  intentional slow content. Gaps above 250 ms are excluded. The late
  count uses only frames with an Android timeline target. Reconnecting
  the display resets these counters.
- Toggle power saving during a session. The Android layer request should drop
  to at most 60 Hz. Moderate thermal pressure imposes the same limit and
  severe pressure lowers it to 30 Hz. Allow 15 seconds below moderate for
  recovery. The guest's boot rate stays fixed until restart.
- Test both 8 GB and 12 GB phones. Check cold launches and camera use with
  other apps resident. Below 1280 MiB and 1536 MiB available respectively,
  or near Android's low-memory threshold, boot skips automatic CPU boosts
  and defers shader replay. Guest apps also get a more conservative estimate
  of available memory. Android still controls process eviction.
- In a foreground session the phone samples available RAM off the UI thread
  every five seconds. The first low reading triggers a second check at
  the next one-second tick. Two low samples, a system warning or less than 128 MiB
  above the Android threshold limits the layer to 60 Hz and pauses optional
  shader replay and touch boosting. Recovery needs three readings with at least
  256 MiB of additional headroom. Power saving and temperature limits still apply.
- Compare drags and pinches during normal use and a long first launch.
  Once the queue fills, repeated moves with the same contacts can replace
  older moves as a group. Verify that releasing, cancelling, switching
  fingers, and S Pen pressure still reach the app.
- Repeat a Metal scene on a cold and warm cache. Compatible Mesa caches can
  survive translator updates. New shaders can still stall on first use.
  Check that a deferred replay runs on the next cool boot with RAM available.
  The phone caps concurrent pipeline builds at three workers on the 8 GB
  model and four on the 12 GB model. Under pressure or without a usable RAM
  reading, it limits the pool to two. The scheduler may run fewer threads.

In the local diagnostics archive, `device.txt` includes a **Foreground phone**
entry for the current boot. It lists the number of foreground readings, minimum
Android available memory, readings under the RAM limit or power saving, peak
Android thermal status and the last requested layer rate. Compare these with a
slow run before changing the GPU driver. A layer request does not count frames.

For a synthetic ten-minute check of the host logic, run these commands in Bash
from the repository root. They replay high-rate drags, interrupted input reads,
audio backpressure, motion samples and changing power, RAM and heat conditions
on the development JVM. This does not exercise real Android services.

```sh
mkdir -p build/phone-soak
javac --release 8 -d build/phone-soak app/src/dev/idroid/panel/{PanelOutbox,PanelOutput,PhonePerformance,MotionAxes,AudioProgress}.java tests/android/PhoneSessionSoak.java
java -Xmx32m -cp build/phone-soak dev.idroid.panel.PhoneSessionSoak 600
```

### 3. Prove launch and update reliability

Run the controlled app above, then repeat with the same developer builds on
the baseline and candidate revisions. For each build record the following locally.

| Revision and build | Screen mode and GPU | Install or update | Cold launch | First interactive frame | Tap after 30 s | Resume | Data intact | Exit evidence |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| | | | | | | | | |

Proposed release criteria for the tested set:

- Three cold launches per app after installation and three after updating, then
  ten background and resume cycles. Require a responsive UI and preserved data
  on every trial. Report rejections, hangs, guest restarts and host exits separately.
- During a pending update, verify an unrelated app can install. Queue a second
  update of the same app and verify build order. Restart the test guest while
  waiting and verify recovery. Check that a deliberately incomplete update
  leaves the previous version runnable. The process check is a snapshot.
  It cannot prevent a concurrent launch during the swap or track every extension.
  If the installer cannot read the process list, the update should fail with
  a retry message and leave the installed version untouched.
- Repeat on fresh and upgraded roots. Compare peak memory, launch latency and
  sustained rendering with the same builds and settings. Investigate any
  regression before promoting the candidate. Keep untested combinations listed.

### 4. Separate local startup from Apple services

In **S23 Lab → Settings → Apps → Apple Account and apps → Check Apple services**,
review the listed destinations before starting the test. A working web page can
coexist with a blocked authentication server. The report includes independent
TLS handshakes to the [four account hosts listed by Apple](https://support.apple.com/en-gb/101555)
and four hosts for listings, the web catalog, artwork and trailers.
These use the guest's certificate checks and send no application data. A pass
confirms connectivity to that host at test time. It gives no account access.
If the iPhone restarts or Android changes its default network during
the check, S23 Lab discards the outdated service report. Open **Check
Apple services** again to test the new connection.

The local iPhone checks compare the model and board from sysctl with
the two registry planes. They also look up the root, platform driver,
chosen, product and IOResources entries. Only two status flags return
to Android. A skipped check gives no evidence about the hardware.
When a local check fails, save your work and restart iOS. Startup
checks the saved registry against the retained firmware even when the
version stamp is current. The repair leaves healthy entries alone on
subsequent boots. Apple Media Services can still report “Failed to
fetch hardware info” when the local model and board checks pass.

Test a signed-out launch, offline launch, cancelled sign-in and service timeout
before any account-dependent flow. In apps you maintain, show the local first screen
before starting optional remote work. Handle unavailable iCloud, StoreKit or account
state explicitly, offer a retry and preserve local work. Keep access checks in place
for features that actually require a valid account or purchase.

The iOS job configuration already starts account services on demand.
`AuthenticationServicesAgent` also depends on the App cryptex. For an older
root, check the local agent status in the diagnostics report and look at
`fwprep-cryptex.log` and `fwprep-job.log` if sign-in UI hangs. When the
background download completes, a subsequent boot installs it. This can restore
the local service. Apple Account sign-in, remote authorization, push, purchases
and iCloud synchronization each require independent validation. Do not claim
support based on a running daemon. Keep credentials and tokens out of test reports.
