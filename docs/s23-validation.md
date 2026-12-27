<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Galaxy S23 Ultra validation record

This record separates Linux host and ARM64 guest results from checks that
need a Samsung phone. The earlier camera and archive tests used the fork
after merging upstream `28f0e57`.
For first setup, keeping an existing installation and running the guest apps,
see [sideload testing](sideload-testing.md).

## Current App Store results

**The native App Store has not installed a free app in these tests.**
Settings reached the sign-in and registration screens. Neither Apple
Account authorization nor TestFlight enrollment has been verified.
The public charts and product information below come from separate
Apple services that work without signing in.

Long-press S23 Lab and choose **Find apps** or
**App Store listings**. This opens the public catalog in S23 Lab’s Android
settings, with the iOS guest stopped or running. **Web page** opens
a browser chooser. **Open in iOS** requires a configured iPhone and
uses the existing link review. No Apple Account credentials enter this
catalog.

| Check | Result |
| --- | --- |
| [Android 16 emulator on `7372b375`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52094989327/job/161082463469) | Apple returned 25 free and 25 paid chart entries, ten results per search, and one result per fixed TestFlight and GarageBand ID. Both IDs, publishers, details and iPhone commands matched. |
| [Settings and StoreKit on `c77d7e7f`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52090363614/job/161071240736) | The iPhone guest reached the empty identifier field for manual sign-in and the age question for registration. StoreKit reported loading both products. The TestFlight sheet showed a welcome screen. The app was absent before and after reboot. |
| [Installed iPhone services on `7372b375`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52094988923/job/161084290761) | The check compared 35 account and store jobs to the matching firmware. The seven download, staging and installation programs were present. The original background transfer events for appstored and itunesstored survived preparation. |
| Regional product lookups | On Linux, the production Java catalog also fetched both products for the UK, Japan, Germany and France. All eight replies matched the Apple developer name, fixed ID and regional URL. Each supplied a price, minimum OS, size, version and category. |
| Regional web pages | A Linux HTTP client with an Android user agent checked Today, Apps, Games, TestFlight and GarageBand for the US, UK and Japan. All 15 pages returned HTTP 200 and regional product links or the requested app. |
| [App Finder 1.0.7 in iOS](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52083833662/job/161060101164) | The unencrypted IPA installed and launched. Top Free, Top Paid, the TestFlight suggestion, result and details all appeared. **Open in App Store** brought Apple’s app to the front. The native view reached **What’s New**. The test failed to verify the product there. |
| [App Finder web menu](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52087402942/job/161063985381) | The test verified the Web control and all three sections, then opened Today in a Safari sheet. Both screen reads identified apps.apple.com and Today, but neither matched a story to the independent US page. The content check failed. |
| [Native store from the icon on `c77d7e7f`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52090360640/job/161072936440) | With tracing off, the first launch showed **What’s New** and **Continue**. A second screen read confirmed “could not” in the body before any input. The test left the button untouched. All eight TLS checks passed. |
| [Native store and account on `7372b375`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52094992526/job/161086790987) | The App Store showed five tabs and **Cannot Connect**. The TestFlight link, HTTPS link and account shortcut also failed. The US public lookup confirmed TestFlight was free. No Get button, installation or launch was verified. |

The Android emulator kept its test file and app UID when replacing a
lower-version fixture signed in the same job. The iPhone 14 setup guide
appeared at 1440 × 3088, 1080 × 2316 and 720 × 1544. All 66 pipe and
IPA checks and 32 camera orientation checks passed. The emulator also resumed
its synthetic camera, FHD+ display and music connection. All 90
Robolectric UI tests passed across Android 16 and 17 using the resources
in the `7372b375` APK. Separately, 51 host tests
exercised IPA validation and staging. No test used a physical Galaxy
S23 Ultra.

At 1080 × 2316, the [guest before the socket update](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52092852221/job/161079320390)
and the [guest after it](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52094992526/job/161086790987)
opened the same TestFlight link. Both passed eight TLS checks and
seven App Store model queries. Both logged the same 18 Apple Media
Services error 12 entries mentioning “Failed to fetch hardware info”
and “Mescal failed”, distributed across the four steps in the
[hardware check](#hardware-and-connectivity-on-a-fresh-iphone-14).
On `7372b375`, the App Store received at least 8 KiB on a connection whose
peer matched a recent apps.apple.com DNS reply. The store still
could not load the product or the account page. The network trace
cannot establish the HTTP response or Apple’s authorization decision.

Two earlier signed-out iPhone 14 guests opened the same TestFlight
product link on `8f11f289`. Both passed all eight TLS checks. In the
[standard guest](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52083391248/job/161054143417)
AppStore received data on a connection matching a recent apps.apple.com
DNS reply. All seven model queries succeeded. During launch the app
could not find a security service at the requested path, although the
registry contained a matching name or class elsewhere. The same 18
error entries appeared later. The trace cannot link those messages
to a particular registry entry.

The standard guest recorded 32 failed FairPlay lookups from AppStore.
The [comparison guest](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52082702686/job/161047698900)
registered the original firmware job on demand. No such failed lookup
appeared, but all 22 first-launch checks showed **Loading**. That run
never reached the screens where the standard guest logged error 12.
The absence of the error in that run does not show that it was fixed.

Two more guests on `2d6c8ece` tested whether the original startup
events mattered. Both passed the model, board, public TestFlight and
eight TLS checks. The [standard guest](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52087759610/job/161065145682)
again showed **Cannot Connect** and the same 18 error 12 entries.
The [other guest](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52086140421/job/161060124610)
retained the service’s original startup events and keep-alive policy.
The test verified that definition before booting. App Store displayed
**Loading** through all 22 checks. TestFlight was absent in both guests.

The APK retains the [upstream service policy](../tools/fwprep/launchd.go).
Even if a download succeeds, the [guest loader](../kernel/loader.cpp)
returns `EAUTH` for an executable with an active
[App Store encryption range](../kernel/macho.h). Neither GarageBand
nor TestFlight ran.

### Hardware and connectivity on a fresh iPhone 14

The [first product run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52056151842/job/160958702552)
and the [run with corrected numeric hardware queries](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52057559202/job/160965684685)
both stopped at **Cannot Connect**. Both recorded 18 Apple Media
Services error 12 entries that mentioned “Failed to fetch hardware
info” and “Mescal failed”. Multiple entries can describe one failure.
Neither run reached a verified Get button.

In the second run, all seven model queries recorded for AppStore
succeeded. One processor cluster query and two registry lookups
returned no match at startup. The 18 error entries occurred later.

| Step in the second run | Error 12 entries |
| --- | ---: |
| After declining personalization | 5 |
| TestFlight product link | 5 |
| TestFlight HTTPS link | 3 |
| App Store account shortcut | 5 |

The guest's four account and four content TLS checks passed. The
native AppStore and akd processes also received bytes on connections
whose peers matched recent Apple DNS replies for apps and accounts.
This identifies traffic to those addresses. It cannot determine the
HTTP response, identify a missing property or establish Apple approval.

The [prepared firmware check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52058774517/job/160968336742)
found 35 account and store jobs, including the original transfer,
install coordination and installation services. Both appstored and
itunesstored declared background URL session events. The updated
firmware preparation keeps those registrations. The product run above
predates this change.

The [iOS transfer check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52058051510/job/160971215318)
downloaded Apple's public TestFlight listing through both foreground
and background URL sessions. Each file passed the product checks.
StoreKit returned a storefront and the guest completed TLS verification
for gsa.apple.com. The native store stopped at its introduction and did
not offer Get. The two files contained listing data only.

The [installed firmware and guest checks](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52059643036/job/160971627880)
validated the iPhone model and board against both registry planes,
the account and store job definitions, and the guest network and
sysctl tests on revision `7227b532`.

The [fresh store test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52060461666/job/160977034096)
with device-tree alias support reached the five tabs and then
**Cannot Connect**. The seven AppStore model queries succeeded.
The trace recorded nine error 12 entries mentioning both “Failed to
fetch hardware info” and “Mescal failed”. This run included the
personalization choice and TestFlight link. It did not repeat the
two other steps in the table, so the lower total cannot establish
an improvement. The guest passed all eight TLS checks.

In the [StoreKit comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52062275131/job/160982703934),
StoreKit 2 returned a storefront before the first App Store launch.
DevProbe retained it while requesting the TestFlight sheet. That
sheet showed the welcome screen. The sheet in LaunchProbe after the
native Store test also showed the welcome screen. No input was sent
to either sheet. Native browsing and the TestFlight Get button remained
unverified. This test ran before the service path change.

In a separate ARM64 VM test, the registry built in the firmware layout
could find IOResources by class but missed its standard path. With the
service tree attached to the common platform root, the path, parent,
child and reverse lookups passed. Seven damaged firmware fixtures
that previously passed the version check were repaired on the next
refresh. A second refresh left each repaired registry unchanged.
The [installed iPhone guest](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52064237493/job/160986794614)
passed the device profile test including the standard IOResources
path, the 35-job firmware check and the network tests.
The [guest on 45611f74](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52070878012/job/161007337168)
also verified the power, diagnostics and surface service paths, app
launch credentials, audio workgroups and renamed files in deep projects.

A complete executable header can survive an interrupted extraction.
The Android installer, firmware preparation and iOS diagnostic now
check the ARM64 segment boundaries of the sign-in helper. A synthetic
file missing its final byte previously passed both setup checks. The
updated checks rejected it and the installer recovered the intact
backup. These checks do not establish that an account can sign in.

## Apple Account and apps on ARM64 Linux

The [first StoreKit run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51930166253)
and [repeat run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51933178256)
used a disposable iPhone 14 guest. Follow the
[iPhone session instructions](sideload-testing.md#running-an-iphone-session-on-arm64-linux)
to repeat the checks. No account, payment, invitation or private app data
was supplied.

In the [three-boot session on `c77d7e7f`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52090363614/job/161071240736),
the unencrypted test app kept its data through relaunch and an update.
CameraProbe used eight simulated frames and decoded a still. DevProbe
loaded a sample, responded to MIDI and exported a 16-track stereo mix
before and after a reboot. The speaker tests found no silent intervals
in this run, but the default mode mixed the channels. The 256-frame
run had a low output level and one test tone was missing. An
[earlier 256-frame run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52082242618/job/161048340908)
recorded four silent intervals, the longest 26.67 ms. These tests
used the project’s fixtures. They did not run GarageBand or use a
Samsung camera.

In the [three-boot session on 8dde32f7](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52066387334/job/160996288613),
Settings reached the identifier field for manual sign-in and, after
a reboot, the age question for registration. The guest passed all
eight TLS checks. StoreKit reported loading both TestFlight and
GarageBand. TestFlight was absent and neither application ran.
CameraProbe processed, encoded and decoded a simulated still.
LaunchProbe retained its data across relaunch and update.

DevProbe loaded its own stereo sample, checked silence while idle and
verified a MIDI response before and after a reboot. The 16-track
offline mix, export and stereo samples passed on both boots. The
256-frame speaker run recorded four silent intervals, the longest
61.75 ms. The 1,024-frame runs had none. The default mode mixed
the two tones and measurement mode played them at low volume.

An [earlier GPU session](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51952577707)
lost Safari in the foreground during registration. Reopening the account
site and iCloud worked. The same run recognized the App Store introduction
again after a downward drag. It confirmed 2× and 3× images in the compiled
catalog, a separate 3× PNG, both Metal readbacks and an available back
camera format of VGA or higher at 30 fps. The Camera screen showed
Photographic Styles and Set Up Later. The test source sent no video.

| Check | Observed result | Still to verify |
| --- | --- | --- |
| Settings | Manual sign-in opened the identifier form. Registration reached the age range screen after reboot. | Completing registration, authentication, two-factor approval, persistence, sign-out and iCloud services |
| Safari | Apple's account creation and sign-in pages rendered. | Completing either web flow and syncing data |
| App Store | Today and Apps showed Cannot Connect. Search opened without results. The TestFlight link and account shortcut did not recover the catalog. | Browsing, search results, Media & Purchases, downloading and running an app |
| StoreKit | Apple's product controller reported success loading GarageBand and TestFlight. The TestFlight controller was presented. | The contents of the product sheets, beta installation and each app's launch |
| Local apps | The Android extractor and the guest installer staged and launched two developer fixtures. The apps exercised UIKit, SwiftUI, SQLite, local Keychain and audio. | Compatibility with any particular third-party build |

The [GarageBand listing](https://apps.apple.com/us/app/garageband/id408709785)
is public. These runs had no GarageBand executable. Audio tests use the
developer fixture's own generated tones. An app can pass its local file
and stereo mixer checks even when the channels mix on the speaker path.
Opening an Apple page, reading product metadata and writing a local
Keychain item do not establish system sign-in. Protected executables
remain unsupported.

The [offscreen ARM64 guest job](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51934159034/job/160575548442)
passed both Metal pixel checks and enumerated the synthetic back wide,
back ultra wide and front cameras through AVFoundation. This job used
software Vulkan for the probe and camera service. The earlier CPU-only
run exposed no cameras, as expected when the guest lacks a GPU. The
separate host test for Android presentation failed on that revision and
passed after the [follow-up fix](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51936997757).

In the [first viewfinder test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51944229445),
Camera reached the foreground, but the synthetic camera sent no complete
frames. The source in that run started after camera discovery.

With the [source listening at boot](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51948976433),
Camera stayed in the foreground and opened a zoom connection. No lens
requested a stream. That run's document browser completed an in-place
reveal of the synthetic audio file at the same location after reboot.
Only Recents was recognized on screen. The test did not confirm a
visible list of tracks.

The [second GPU session](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51937808661)
repeated the Metal tests and camera discovery. The speaker played the
997 Hz signal without a detected gap. It mixed the two independent
channels even though the app mixer preserved them. Replacing the built-in
iPhone speaker with an analog headphone endpoint produced no usable
signal. [Advertising a USB output](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51940425045)
delivered zero frames to the host. The driver keeps the built-in speaker.

In that same USB experiment the second developer fixture wrote an
app-owned project and read all 16 stereo CAF files under NSFileCoordinator.
It read the same project after reboot and retained preferences and a local
Keychain marker. The system document picker opened and Files showed Recents.
These checks did not select a file or import a project into another app.

The [dual-stack build on an IPv4 runner](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51942549231/job/160603036468)
reported IPv4, service DNS and global DNS through configd on both boots.
It had no IPv6 address. The four Apple Account TLS checks passed. Settings
opened the identifier form and Safari displayed the sign-up form. On
reboot the test saw registration text but did not locate the link reliably.
The introductory page still covered the App Store. No account was created.

In a [two-boot session](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51946835521),
the system resolver also found account.apple.com, apps.apple.com,
gsa.apple.com and testflight.apple.com on both boots. The App Store
tab names appeared along with the introductory text after scrolling. No account
page was confirmed. DevProbe read all 16 stereo tracks after reboot but
did not confirm a visible document browser.

The [manual sign-in and Safari run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51956333144/job/160644413881)
showed both the Settings identifier form and Apple's account creation
form in Safari. In the [platform run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51957652962/job/160652037639)
Safari exited on the first account creation launch. The account home
page and iCloud opened later. The run failed the initial Safari check.
DevProbe identified iPhone14,7, iOS, phone idiom and 3× scale at 360 × 772
points and 390 × 844 after reboot. Both Mac Catalyst and iOS-on-Mac flags
were false. A local WebKit page reported an iPhone user agent and
platform, touch and JavaScript. AuthenticationServices created an Apple
ID request with no scopes. No authorization was requested. The camera
test deferred Photographic Styles and saw Photo, with zero preview frames.

The [first live install check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51962791823/job/160667926920)
failed. Both boots resolved Apple's public TestFlight metadata. Settings
showed the Apple Account identifier form and the sign-up form opened in
Safari. App Store still displayed What's New after scrolling and reboot.
The TestFlight URL sent to the foreground store produced no new frame
within 45 seconds. The test did not verify two categories or send Get.
TestFlight stayed uninstalled. The run recorded no pressure exit for the
monitored account daemons. It saw an idle exit for devicecheckd.

The [display size check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51968224586/job/160682933661)
also tried reopening TestFlight from Home and launching the store at
520 × 1116 points. The feature list remained visible even at that width.
The US TestFlight listing matched Apple's identity and zero price. No
Get request was sent.

The [four-boot test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51970752330/job/160691517026)
verified an install, relaunch and in-place update of two unencrypted
apps. LaunchProbe handled two taps on each launch and its data survived
the update. GroupProbe retained its private preferences and group data.
IsolationProbe did not receive the other app's group container. DevProbe
read back its preferences and local Keychain item. The test did not open
the share extension. This run failed the optional camera and store checks.
The camera dialog stayed open, and neither store layout got past the
introductory screen.

The [first Vulkan composition test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51973302430/job/160693246183)
showed the blue Continue button on the native App Store introduction at
720 × 1544. Both readings came at the end of the observation period.
The test did not press the button. The Vulkan driver ran on a Linux CPU.

With [more time to render](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51975386383/job/160699853096),
the test identified Continue twice on the same screen and tapped it.
The App Store advanced to a privacy choice. The run left that choice
untouched and did not reach the catalog or TestFlight's Get button.

The [next confirmed screen](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51979013398/job/160711303199)
showed Turn Off Personalized Ads. Two independent readings agreed, and
the test selected it on a disposable guest. The App Store then showed
tab names, a connection error and Retry. No category page was verified
and no Get request was made. The IPv4 path, both resolver checks, the
account and store reachability checks, the four Apple Account TLS
connections and the public TestFlight lookup all succeeded in that run.
The apps.apple.com header request returned a redirect.

At [720 × 1544](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51980453889/job/160715825169)
the test saw all five tab labels. It retried the failed feed once and
opened the TestFlight link from Home. The connection error persisted.
At [1080 × 2316](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51982164582/job/160722286015)
the test confirmed en0 as the primary IPv4 interface and completed TLS
connections to the listing, web catalog, artwork and trailer hosts. It
tried Apps after Retry on Today. Apps still showed the error, as did
the requests for TestFlight and the store account page. There was no
verified Get button, download, registration or launch. The guest logged
84 failed lookups of the FairPlay service by store clients. The upstream
firmware policy omits that service because missing Apple hardware can
stall locationd. These counts alone cannot establish why the feed failed.

The [original service comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51984574749/job/160733589628)
restored the firmware's unmodified service on demand in a disposable
guest. The public TestFlight lookup succeeded and the failed service
lookups disappeared. The App Store showed Loading through all 22
observations. The test never reached a category or a Get button.
The APK keeps the original upstream policy.

In the [first Ethernet comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51985421111/job/160732989885)
Network.framework reported a satisfied Ethernet path with DNS and IPv4
on both boots, yet the public TestFlight lookup failed DNS. The
[compositor check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51986266622/job/160737376061)
had the same problem. The test acquired Android's publisher lock without
supplying the runner's resolver list. On Linux this disabled the only
available resolver. Commit `f6f749e1` supplies the host nameservers
while holding the lock on the runner. Android's DNS policy is unchanged.

The [corrected Ethernet run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51988069351/job/160742068952)
passed the public lookup and all four store content TLS checks. The
What's New page persisted after Continue. The trace included ten Cocoa
4099 errors, meaning an XPC connection was invalidated. That code alone
does not identify the failed service. No Get was sent.

The [two-boot Ethernet check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51988078232/job/160743918555)
found an IPv4 route, DNS and the public TestFlight record on both boots.
Settings opened manual sign-in. After a reboot the test navigated to
**Don’t Have an Apple Account?** but could not identify the page that
followed. Safari showed the registration form. The legacy StoreKit queue
in LaunchProbe returned no storefront. A later StoreKit 2 query in
DevProbe did return a storefront. Neither query authenticates an account.

In the [HD+ compositor check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51990666307/job/160749289990)
the introduction remained visible after Continue. The test withheld a
second tap because it detected error text. All 11 Cocoa 4099 errors
mentioned CommCenter. The firmware service table confirmed that the
guest had omitted that job. Store clients also tried to contact the
omitted ad privacy and FairPlay jobs. These observations identify missing
connections without establishing which ones prevented browsing.

In the [ad privacy comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51993942509/job/160761224902)
the store reached Search after Retry and Apps failed. Two screen reads
confirmed the heading and tab bar. Neither recognized a loaded category.
The public TestFlight listing was free, but the product link still
showed Cannot Connect. In DevProbe the payment queue initially had no
storefront. StoreKit 2 returned one, and the same queue then had one
immediately and three seconds later. In a separate process, LaunchProbe
showed an App Store welcome sheet. There was no confirmed Get button.

In the [three-boot account and update check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51991626659/job/160759662218),
Settings opened the identifier form. On the last boot, following
**Don’t Have an Apple Account?** produced two matching reads of the
age range screen. No age was selected. Both local app updates opened.
The second LaunchProbe build lacked the coloured button needed to
verify touch. GroupProbe found inconsistent preferences or group data.
The job failed both update checks.

In that run, standard playback gave 2.1 dB left and 4.1 dB right
separation. Measurement mode gave 60.5 and 65.6 dB respectively, but the
first section was too quiet or short to pass the calibration check.
The mixer in the test app preserved stereo on both launches. This
comparison does not change any other app's playback mode.

The [three-boot repeat](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51996846915/job/160774155724)
passed after building both fixture versions with the touch checks and
letting iOS background GroupProbe before reboot. LaunchProbe installed,
relaunched and updated in one data container. GroupProbe retained its
files and preferences. IsolationProbe could not access the other app's
group. Both 16-track exports reopened with the expected stereo samples.
Settings reached the identifier and age range forms again. iOS closed
the background Settings process after Safari opened. The test did not
enter account data or verify native store browsing.

On the second and third launches the measurement-mode output separated
the two tones by 103.4 and 105.0 dB. The 997 Hz calibration signal
lasted two seconds without a measured gap, but its left peak was only
−54.7 dBFS and it failed the phase check. Requesting two channels on the
third launch made no measurable difference. This measures the guest
speaker socket before Android playback.

The [cellular service comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51994786871/job/160767809106)
restored both original CommCenter job variants on demand. All four
content TLS checks and the public TestFlight lookup passed. The earlier
CommCenter lookup failures and Cocoa 4099 errors disappeared. The
informational page persisted after Continue. The screen contained an
error marker, so the test withheld further input. The runner has no
modem. The Android build keeps the previous cellular policy.

Eight checks in the ARM64 socket test failed when `connectx` rejected
every initial data vector. The full suite passed after `4cca0151`.
Local TCP and UDP receivers each received the seven expected bytes
once, including a TCP test that waited for a pending connection before
sending. This comparison cannot establish which calls the store uses.
The [iOS network suite](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51997585249/job/160772362132)
also passed with the new IPv4 and IPv6 datagram checks.

The separate [network service proxy](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51997089542/job/160772998198)
and [network diagnostics service](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51998237081/job/160780152658)
comparisons both stayed on What's New. The latter included the socket
change. Both recorded 11 pending connections and 11 unsupported network
policy calls. Neither reached Get. The two counts alone cannot establish
that the calls belong to the same requests.

The [FHD+ run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52000213098/job/160784632769)
and [ad privacy repeat](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52002084309/job/160789906131)
stalled on the welcome page. The first recorded 12 unsupported
`COPY_ROUTE_STATISTICS` requests and 30 rejected `SO_CONNECTION_IDLE`
options. The second recorded 11 and 28 respectively. The kernel changes
in `c07ad38b` passed the [network and NECP guest tests](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52003846741/job/160794735049).
In the [next store run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52003846152/job/160795502534)
neither error appeared. All four Apple Account and all four store
content TLS checks passed, but the guest still showed What's New after
Continue. The test detected error text and sent no further input.
These socket fixes alone did not restore browsing.

For the [reboot comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52005589685/job/160799551076)
the first boot checked network access and shut down before any store
launch. On the second boot, both recognition modes detected the words
“could not” on the first What's New screen before any input. The test
left Continue untouched. This run cannot establish which UI element
contained the words or whether a real error appeared.

In the [StoreKit first run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52007435063/job/160805907627)
DevProbe started before the App Store. The payment queue initially had
no storefront. StoreKit 2 returned one and the same queue then had one
immediately and three seconds later. The App Store opened for the first
time after this check and still showed What's New with an error marker.
The test sent no Get request.

In the [run without tracing](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52008664541/job/160810484482)
the App Store showed a single Continue button on What's New. Two reads
agreed on the button and the screen changed after the tap. Reading the
affected line separately confirmed “could not” in the body of the page.
It did not identify the subject of the error. The test withheld the
second tap. No categories or Get button were confirmed.

In the [DNS comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52011613404/job/160817601021)
the App Store itself received six IPv4 answers, including three for apps
subdomains. Account and store services received answers too. The trace
showed a Media Services timeout before opening the store. During launch
two Cocoa 4097 errors mentioned a registered service. The same first
screen problem persisted. Name resolution alone does not confirm an
HTTP response, a working Apple Account or an install.

The [first launch via TestFlight search](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52012185392/job/160823297354)
got past What's New and declined ads personalization. The App Store
showed TestFlight in the header and five tabs. The next read showed
a connection error, with no separate result confirmed. The direct
product link and the US HTTPS listing also reached the connection
error. The trace included five cancelled requests, three after the
privacy page and one during each product link. These events do not
identify a specific failed request or explain its cancellation.
StoreKit 2 again returned a storefront in DevProbe. The product controller
in a separate fixture showed welcome text and no confirmed listing.

The [introduction error comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52013909224/job/160828614685)
confirmed the error on What's New but did not confirm Home after the
Home button. It skipped the two StoreKit fixtures. The next
[thread test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52014851350/job/160829959056)
passed the signal delivery and thread shutdown checks. The store trace
had previously recorded five missing thread shutdown calls during launch.
Correcting those calls does not by itself establish store connectivity.

In the [repeat native search](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52015836519/job/160832820181)
the missing thread calls disappeared. The App Store and all three
traced media services each reported TCP connections with at least
8,192 bytes received. These counts include protocol overhead and do
not identify any request. Search displayed the TestFlight heading
and five tabs, followed by Cannot Connect. Five request cancellations
were observed again. Neither product link reached a verified Get
button. LaunchProbe's StoreKit callbacks succeeded, but the presented
sheet still showed a welcome screen.

In the [direct Apps category check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52020685741/job/160850877476),
the guest passed the introduction and declined personalized ads.
Apps still showed Cannot Connect after Retry. Games showed the same
message. Neither the TestFlight search nor its links confirmed a product
page. The service trace showed seven cancelled requests across the run.
The [StoreKit recommendation check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52022327085/job/160856720440)
received a storefront, then a StoreKit error while requesting a TestFlight
card. It did not confirm a return to Home, so no native store launch was
tested in that run.

The [direct TestFlight product check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52025656557/job/160867098564)
reached Cannot Connect. The fixed phrase “failed to fetch hardware info”
occurred 24 times in the temporary guest diagnostics. Eight occurrences
followed the privacy screen, nine accompanied the native product link,
five accompanied the HTTPS link and two occurred during StoreKit checks.
Fourteen of the lines mentioned Apple Media Services error 12. These
counts include repeated reports of the same error. They do not identify
the missing information or establish how many requests failed.

In the same guest, apps saw the iPhone 14 machine name, an iPhone
interface, iOS and the expected display size. The network path had
IPv4 and DNS. StoreKit 2 returned a storefront and both product sheets
showed a welcome screen. No Get button, installation or launch was
confirmed. The test never supplied an Apple Account or accepted terms.

The [offline audio test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51980017682/job/160714989759)
used AVAudioEngine to mix 16 stereo tracks at 48 kHz. DevProbe exported
the audio, reopened it and checked the stereo samples on both boots.
CameraProbe received permission to use the synthetic test pattern and
configured a session, but the guest did not start delivering frames.
Neither test involved a GarageBand executable or a physical camera.

In the [camera order check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51982797395/job/160724123769)
CameraProbe started before the Camera app. Its scene was in front, its
connection was active and enabled and its synthetic camera permission was
granted. The session returned AVFoundation error −11800 with underlying
OSStatus −12787. No output stream opened and no video frames arrived.
Settings and Safari showed the identifier and sign-up forms again.
On the second boot the
registration question appeared above the two sign-in options. The test
expected it below them and did not follow the link.

In the [preview comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52002330250/job/160791965162)
the same authorized VGA session failed with and without the preview
layer. In both cases the provider saw the device clock and stream
formats queried. It never received an output configuration or a request
to begin streaming. No frames crossed the camera socket. The separate
[macOS provider test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52007132424/job/160800672189)
confirmed that 1,024 repeated queries reused one default configuration.
An override took effect and clearing it restored the original configuration.
The caller's copy remained valid after the stream closed.

The [full HD camera test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52008042523/job/160808435383)
confirmed a 1920 × 1080 source and an active matching format in
CameraProbe. The authorized app was in front with an active, enabled
connection. As with VGA, AVFoundation returned −11800 with OSStatus
−12787 both with and without the preview layer. The provider did not
receive an output configuration or start a stream. Changing the
resolution alone did not recover the preview.

The [calibrated Full HD test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52011826440/job/160823105009)
added pixel pitch, focal length, aperture and autofocus support to the
three synthetic lenses. The provider then received an output
configuration, opened a stream and delivered its first frame.
CameraProbe confirmed a running session and 1920 × 1080 buffers. The
host sent seven full frames. Some property requests still reported
−12787, so those messages alone do not imply failure. This result
covers the software video path. It does not establish that still photos,
other apps or the physical lenses work.

The [repeat Full HD session](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52015980740/job/160831604599)
received matching buffers and sent eight complete frames with the same
synthetic calibration. Settings also reached the registration age screen.
It did not select an age or create an account.

With the simulated Galaxy S23 Ultra lens data, the [rear wide test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52019060957/job/160846081498)
sent seven Full HD frames. CameraProbe requested one still, processed
it, and decoded the encoded image in memory. A later LaunchProbe touch
failed in that job. The [front camera](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52021242942/job/160852228320)
received nine frames. In the [ultra-wide test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52023188944/job/160857631902),
CameraProbe reported an active Full HD format and a connected input,
but startup failed with AVFoundation error −11800 and OSStatus −12780
before the provider received output settings. In the same run, the stock
Camera app opened the rear stream and the test source sent 359 frames.
Its Photographic Styles screen was still visible. The test did not
verify a changing viewfinder or a physical camera.

The [ultra-wide repeat](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52027331506/job/160868231466)
passed after removing distortion expansion for the processed ultra-wide
stream. CameraProbe selected that lens and verified Full HD output. The
source sent nine frames. LaunchProbe registered both taps, including one
after 30 seconds. The stock Camera opened the back stream and received
the Photographic Styles setup screen. The test did not verify that a
changing image appeared behind it.

In [apps mode](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51985971415/job/160738953956),
LaunchProbe reached the foreground and created its local record. The
first tap did not register, stopping the run before the video check.
The disposable fixture now shows a different full-screen button colour
for each tap. The test requires the matching frame and tap count before
input, and runs the camera check independently.

A separate memory test in an ARM64 Linux VM reproduced a shutdown while
a priority assertion was active and again during the App Store's wait
after release. Both pressure checks now use the assertion and its release
time. At 5% memory available under the 8 GB model's thresholds, the
service was eligible for cleanup after 60 seconds. At 3% it remained
eligible in the critical tier. The [ARM64 runner](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51972535748)
also passed the host and guest suites. These tests use simulated pressure
and do not involve an Apple Account.

### Public browsing from iOS

The [initial App Finder chart test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52028702817/job/160874743459)
installed the regular, unencrypted App Finder IPA through the iPhone
inbox. Both Top Free and Top Paid showed at least three names from the
corresponding public Apple feed in two reads of each page. Search showed
the TestFlight and GarageBand suggestions. The test did not confirm a
tap on a suggestion, results or product details. This separate app cannot
confirm sign-in or install apps from the App Store.

The [later run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52036559199/job/160897515236)
discarded screen reads during a loading transition. It confirmed both
charts, selected **Search → TestFlight**, matched Apple and Free on the
result row, and confirmed the app’s version and iOS requirement on the
details screen. No input was sent from that screen.

### Public browsing from Android

The **Browse apps.apple.com in Android** menu item opens the public site.
With an Android mobile user agent, a Linux HTTP client followed Apple's
[Today](https://apps.apple.com/us/iphone/today) page to
[Games](https://apps.apple.com/us/iphone/games), then
[Apps](https://apps.apple.com/us/iphone/apps) and a product page.
The three categories contained 59, 201 and 214 distinct product IDs in
that sample. All 451 distinct product URLs passed the Java share, VIEW
and product-command tests. These counts change as Apple updates the site.
This test covers public links only. The native App Store checks run
separately inside iOS.

In the [iPhone web comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51998810408/job/160785553206)
both HTTPS searches for TestFlight and GarageBand opened the native
App Store through universal links. The session did not confirm either
result in Safari or select an app.

All eight tested product pages, including GarageBand and TestFlight,
returned titles starting with a left-to-right mark. A title followed by
the URL on a second line failed the previous text-share parser in all
eight cases. The revised parser returned the correct product URL once
for each pair. A separate replay used 581 names from catalog tiles with
the same page-title format. All passed. These checks supply text directly
to the share parser and do not exercise a Samsung browser.

The [Android 16 emulator run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52013047505/job/160819707315)
upgraded the APK with its UID and private test file intact. **Find iPhone
apps** received 25 free and 25 paid US chart entries from Apple and ten
results each for TestFlight and GarageBand. Both products matched Apple's
listing and the iPhone command. A separate local replay of public US, UK and
Japanese responses checked all 129 returned rows. These tests did not
install an iOS app or sign in.

Apple also returned 25 top free apps and seven TestFlight search results
for Kosovo (`XK`). The extended Android 16 and 17 replays checked all
161 entries across the four regions. An unknown system region falls back
to US. Entering an invalid or overlong code in the catalog keeps the
dialog open. The tests also close the menu while a chart is loading
and check that no result appears after dismissal.

In the [metadata check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52023431900/job/160856528291),
the emulator received both charts and both searches, including the price,
minimum OS, size, version and category for GarageBand and TestFlight.
The [repeat](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52025203132/job/160858554011)
received only the GarageBand results. It did not report why the other
three requests failed. A subsequent change reports fixed failure categories
and lets users retry a failed page without retyping their search.

## Android menu and installer

After the [upstream package manager change](https://github.com/tiann/iDroid/pull/5354),
the fork’s Apple Account warning still checked for a retired launch
option. The boot test reproduced the missing warning with the two
current options, then passed after the merge fix in `b67d1f61`. The
package manager stays off by default. Enabling Irisin replaces a
previous Sileo environment and its packages. Ordinary IPA installation
does not require enabling it. The same upstream change removed two
process declarations the fork still uses to avoid replacing a running
app. Commit `c77d7e7f` restored them in the IPA update code. The
regression test now includes the header before defining its test
functions so a missing declaration fails compilation.

The [ARM64 guest on `52ce83eb`](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52092813299/job/161077406504)
passed the installer, network, `setattrlist`, `spawnsetsid` and
`exec_cloexec` tests. The extended open test checked two handles to
the same file. Only the handle marked close-on-exec closed when the
child loaded a new program. The parent kept the file’s access control
list. The only change between `515637fa` and `52ce83eb` was to compile
the new descriptor test with the older build SDK.

After merging the [socket changes](https://github.com/tiann/iDroid/pull/5353)
on `7372b375`, the ARM64 VM passed the socket, process, file port,
Wi-Fi, Bluetooth audio and semaphore tests. The socket test also
confirmed that a local client could turn off broken-pipe signals
without changing its peer or losing its negotiated buffer sizes.
The [iPhone guest](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52094988923/job/161084290761)
passed the new socket tests with one [documented difference](../tests/abi/deviations.txt)
from XNU. When a connection has already queued, the guest copies
the listener’s current flag at accept time. This covers local network
behavior independently of Apple services.

The model tests cover all nine Galaxy S23 Ultra model strings in the
[Google Play device list](https://storage.googleapis.com/play_public/supported_devices.csv)
at the time of testing. SC-52D and SCG20 both missed the S23 Ultra detection,
GPU and compact camera tests before adding the Japanese names. All three
tests pass with those names, with unrelated models and manufacturers excluded.

The [Android upgrade test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52009340075/job/160807849820)
installed two version codes built from the same revision in order on a
disposable Android 16 emulator. The app retained its UID and private test
file. At 1440 × 3088, 1080 × 2316 and 720 × 1544 the iPhone 14 option
was visible and Start was enabled. The run also passed 62 pipe and
archive checks and 32 orientation checks. It stopped before firmware
installation. It cannot establish migration from an earlier firmware
layout or measure performance on an S23 Ultra.

- The [Android resolver check](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52005218173/job/160794562430)
  resolved six Apple hosts. TLS failed for `gsa.apple.com`.
  The [eight-host comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52006217723/job/160797786621)
  and [repeat](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52007132424/job/160801874266)
  reproduced a certificate error for that host with both iDroid's reader
  and Android's own resolver. The other seven passed. The iPhone guest
  uses its own TLS stack and completed this handshake in a separate Linux
  job. These comparisons do not test authentication on a Samsung phone.
- With [explicit SNI on Android 16](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52061838481/job/160976499335),
  both Android paths and the Linux runner's TLS client failed certificate
  verification for gsa.apple.com. All other Android TLS checks passed.
  The same emulator passed the public catalog, 66 pipe and IPA checks,
  32 camera orientation checks, synthetic streams, camera resume, music
  startup and AudioTrack drain. The job failed its eight-host requirement.
  A [repeat with certificate error categories](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52062772165/job/160979471807)
  reported an untrusted root in the chain (X.509 error 19) on the Linux
  runner. Both Android resolver paths again rejected the certificate.
  The iOS guest used its own trust evaluation and completed a TLS
  handshake with that host in the native product tests. These checks
  ran on separate machines. They cannot identify the certificate chain
  a Galaxy S23 Ultra will receive.
- In a local Linux socket test, the buffered Android DNS reader in
  `8e0cb8d7` took one receive call instead of 34 to parse eight queued
  IPv4 and IPv6 answers. With 32 answers it took two calls instead of
  130. Each size ran 5,000 times with the same answers. The test measures
  a complete local reply and excludes network latency.

- The [Android 16 test of aae24436](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51998581636/job/160773245182)
  passed at all three display sizes and confirmed that reconnecting
  discards a stale volume sample. A [second test](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52000616652/job/160779823868)
  used the APK's ARM64 display library and generated 1080 × 2316 frames.
  Each of four SurfaceView attachments presented a new frame and released
  both buffers, including two detachments during a pending update. This
  did not reproduce the freeze in [upstream issue 5284](https://github.com/tiann/iDroid/issues/5284).
  The test used Android's software renderer and no third-party add-ons.
- On Android 16 and 17, reopening Check Apple services after a guest
  restart could display a saved result from the previous boot. Both
  tests reproduced this on the earlier code. All 44 Robolectric checks
  passed after tying a result to one boot and one default network.
  Simulating a handover during a check suppressed the late result and
  the repair button. The separate Java replay of Android callbacks
  verified a replacement with the same address and a delayed loss
  callback from the old network.
- The [Android 16 run of 3ac121be](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51980955998/job/160718658572)
  passed the same installed APK, media, share filter and display checks
  as c9c8ab17. Its iOS helper retained the four consented Apple Account
  TLS destinations. The extra store content checks run only in the
  disposable Linux test.
- [Build c9c8ab17 on Android 16](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51979016543/job/160711036573)
  passed the decoder, 62 pipe and IPA, 32 camera orientation, synthetic
  camera resume and silent music reconnect checks. The installed ARM64
  build ran through Android's native bridge. It handled the expected
  App Store and TestFlight intent filters, showed the iPhone 14 option
  and enabled Start at 720 × 1544, 1080 × 2316 and 1440 × 3088. This
  job checked the Android front end without downloading iOS.
  The separate 40-test Android 16 and 17 Robolectric suite covered the
  optional GPU Driver shortcut, a second share arriving during startup,
  cancellation and an expired link. The shortcut appeared on a simulated
  S23 Ultra using CPU composition with Turnip available. Opening the
  shortcut left the configured renderer unchanged.
- The [signed Android 16 run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51974392806/job/160696400450)
  passed 62 checks for IPA handling and interprocess communication, 32
  camera orientation checks, synthetic camera resume and music-mode
  reconnect. At all three display sizes the iPhone 14 option appeared
  and Start was enabled. No firmware was installed on the emulator.
- A deliberately slow Android document provider held the app name lookup
  while the picker remained responsive. Cancelling left the guest closed.
  A mixed selection of a repeated IPA, a TIPA and an APK queried each URI
  once and forwarded just the two iOS packages. A missing file name was
  passed on to the content check. These cases passed in the 34-test
  Android 16 and 17 Robolectric run.
- The [Android 16 emulator job](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51955323371)
  ran the production DEX files in a separate, offline test package. It
  passed 59 checks of private pipes, Apple commands, native IPA validation
  and inbox publication. A file named with the TIPA extension, an APK
  asset slice and a one-shot pipe staged successfully. A short pipe and a
  full transfer ending with a provider error left no published app.
  The emulator ran x86-64 with a 1080 × 2316 display at 480 dpi.
- Android's runtime closed a reused inflater after the first compressed
  entry on `46155aa1`. The desktop JDK had kept it open. With
  [the fix](https://github.com/shahrdazri-ctrl/iDroid/commit/958e59b3),
  an independent Android 16 virtual device staged both LaunchProbe and
  DevProbe and passed the [decoder test](sideload-testing.md#checking-compressed-ipas-on-android).
  A standalone Android 16 ARM64 run also passed both staging tests and
  the decoder and CRC checks. This used the ARM64 ART interpreter under
  software CPU emulation with the production JNI library. The full Android
  system did not finish booting in that configuration.
- The [signed APK run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51959541197/job/160649476754)
  ran the ARM64 panel library through Android's native bridge. The 59
  transfer and command checks and 32 JPEG comparisons passed. The
  first-run guide opened at 720 × 1544. The test failed when the larger
  display override put Start outside its expected area.
- The [repeat with a physical 1440 × 3088 emulator panel](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51962787873/job/160667114721)
  passed all three resolutions, opened the processor and kernel report
  and verified which App Store and TestFlight URLs the installed app
  could receive. The APK used ARM64 translation. This step stopped before
  guest setup, keeping the first-run screens separate from the iOS tests.
- [The Android UI tests](sideload-testing.md#checking-the-android-apps-menu-without-a-phone)
  used Robolectric 4.18.1 to load S23 Lab's compiled resources
  on Android 16 and 17. It used 360 × 772 dp at 320, 480 and 640 dpi,
  corresponding to 720 × 1544, 1080 × 2316 and 1440 × 3088 pixels. The
  harness opened the account menu, cancelled each wait for the guest Home
  Screen, checked the web choices and service consent text and rejected
  an invalid URL. It also sent a public GarageBand link to SendActivity,
  checked its normalized destination and confirmed the token worked once.
  The menu checks across both versions include a TestFlight invitation with
  a separate page title and a text MIME type with a character set, browser
  intents, conflicting attachments, the sign-in helper repair option and
  opening the public catalog without extras before the guest is ready.
  On `ea156784`, the combined menu and camera suite passed 24 checks.
  It also verified that the advice about possible tweak interference
  follows the current iOS boot and disappears after a clean restart.
  The menu could lose a request when focus arrived before resume. Retesting
  with both events and a return from picture-in-picture opened it once.
  The guest-ready flag and installed files were simulated. These runs
  did not boot a guest from Android or measure the One UI keyboard.
- The [installer change](https://github.com/shahrdazri-ctrl/iDroid/commit/16bacbc4)
  removed 5,500 readlink and 495 newfstatat calls in a Linux strace of
  500 entries grouped in five folders. The staged path was eleven components
  deep. Each destination still has its own canonical path check.
  In 50 pairs of extractions to temporary memory-backed storage, alternating
  order within one Java process after ten warm-up pairs, 37 pairs were
  faster. Separate 12,000-file runs were noisy enough to reverse the result.
  Both versions extracted a synthetic 1,862,270,976-byte package of stored
  files with a 64 MiB Java heap. Large-file timings were inconclusive.
  The sample packages contained no third-party app resources.
- Reusing a DEFLATE decoder per extraction reduced Java allocation on the
  extracting thread. On a Linux JDK with a 64 MiB heap, each row shows
  medians from 12 alternating pairs after six warm-ups. Every fifth file
  was stored, the others were deflated. The measurement covers extraction
  through CRC and size checks into a temporary directory on tmpfs. It
  excludes indexing, native allocations, app registration and launch.
  These are cumulative bytes allocated, not peak memory. Elapsed times
  varied in both directions.

  | Files × uncompressed size | Separate decoders | Reused decoder |
  | --- | ---: | ---: |
  | 750 × 512 B | 1,797,176 B | 1,479,612 B |
  | 500 × 8 KiB | 4,344,332 B | 1,081,584 B |
  | 380 × 64 KiB | 20,775,752 B | 881,952 B |

- A separate test measured the ZIP index scan and iteration before
  extracting any files. The installer now reads record fields in the
  directory window and materializes independent entries only for the
  consumer. A Linux JDK with a 64 MiB heap and 50,000 small stored assets
  allocated 17,807,120 bytes on the reading thread, down from 39,007,056
  at `7061361e`. With 8,000 entries in reverse directory order the
  figures were 4,647,936 and 10,663,760 bytes respectively. These are
  medians of 15 passes after eight warm-ups, excluding the creation of
  the archives. The checksums over sizes, name lengths and local offsets
  matched. Timings varied between runs. Neither case measures peak memory
  or the duration of an installation on a phone.

- Four parallel streams reading separate 8 KiB stored entries reproduced
  incorrect bytes and out-of-bounds copies in the shared local ZIP window.
  A refill, header read or copy now holds the same window lock. Three
  stress runs each read all 512 entries correctly, including CRC checks.
  The production installer continues to unpack one entry at a time.

- Some IPA packers list files in a different order than they store
  them. The installer now reads adjacent directory records together
  in either direction, within its existing buffer. A Linux file trace
  counted positional reads of a single test package during indexing
  and iteration. The three 8,000-entry files gave identical checksums
  over the ordered names, offsets, sizes and CRCs. The test excludes
  extraction, app registration and launch.

  | Central directory | Before | After |
  | --- | ---: | ---: |
  | 8,000 entries reversed | 8,031 | 47 |
  | 8,000 entries with one moved group | 7,477 | 46 |
  | 8,000 entries shuffled | 8,031 | 8,025 |
  | 50,000 entries in order | 183 | 183 |

## Display and startup checks

- The app launch check reads the live clock limit once per
  [CPU frequency policy](https://docs.kernel.org/admin-guide/pm/cpufreq.html)
  and stops when a performance core beats every other allowed group.
  Both simulated S23 Ultra layouts needed two reads instead of eight
  at full speed and three or four when capped. An ARM64 comparison
  varied the allowed cores, power limits and read failures. Across
  640,640 cases the placement decisions matched and the number of
  reads fell from 2,946,240 to 1,691,312. Only policy membership
  survives a launch. Phone startup time remains unmeasured.
- The ARM64 Linux VM compared the original linear scan to the
  build-time index for 160 system property names. All 20,498 comparisons
  matched, including malformed names and both CPU topologies. Across nine
  alternating trials, the median time to resolve 20,000 names drawn from
  the tables fell from 656.7 ms to 16.3 ms. The same number of absent
  names took 1,059.6 ms and 5.6 ms respectively. This QEMU test isolated
  name lookup. It excludes property values, system calls and app startup.
- In an ARM64 VM, a full IOKit traversal of 836 simulated entries
  returned the same entries in the same order after the [iterator
  change](https://github.com/shahrdazri-ctrl/iDroid/commit/688ea57d).
  Allocations fell from 233 to 13. Instrumented `memmove` calls moved
  10 bytes instead of 1,272,202. The test measures registry work only.
- Home swipes and ordinary scrolling now use the same refresh limit.
  Android 16 and 17 UI tests covered a 120 Hz guest, focus loss, a
  refresh preference change during a swipe, 60 and 30 Hz thermal limits,
  battery saver and recovery. These tests exercise the policy in Java.
  They do not measure the frame rate on a phone.
- On a live 120 to 60 Hz transition, the display reader can now start
  the release timer ahead of the next swap. A Linux test compared
  `5ebda929` and the change in four alternating 1,000-cycle runs per
  build, each using two logical CPUs. Each cycle sent five 120 Hz
  submissions, changed the live period, submitted four frames and
  stopped the timer. The median of the four run medians for the four
  submissions fell from 40.8 to 0.25 microseconds. Including the period
  change, it fell from 41.0 to 27.3 microseconds. Starting the thread
  still costs time and high percentiles varied between runs. A separate
  ARM64 Linux VM test counted 30 heap allocations during 30 timed
  releases after warmup before the change and zero afterward.
  These tests exclude Android presentation and physical display latency.
- The 8 GB and 12 GB profiles now use a single Android memory reading
  to select the GPU worker count and whether to defer shader replay.
  Under pressure both select two workers and defer replay. The worker
  that finishes compiling a library now transfers its buffer to the
  cache writer. A 1 MiB test verified the allocation was preserved
  and only one write was queued, even with a duplicate request.
  No launch time improvement has been measured on a physical phone.
- The [S23 Ultra](https://news.samsung.com/global/take-your-passions-further-with-the-new-samsung-galaxy-s23-series-designed-for-a-premium-experience-today-and-beyond)
  profile uses the active Android display mode. The narrow preset reduced
  the automatic guest buffer from 1170 × 2508 to 1080 × 2316 in the test,
  about 15% fewer pixels. Manual iPhone sizing remains available.
- An unscaled 10-bit ramp exposed a wrong pixel at x = 3071 on Mesa
  software Vulkan. The corrected shader passed at widths 720, 1080, 1440
  and 3840 on two Mesa versions. The local reims-vgpu suite passed 1,923
  tests, with 81 ignored. This measures rendering correctness on Linux.
  Adreno performance and thermal headroom require device measurements.
- After syncing through `79ba4873`, [every patch in both GPU series
  compiled](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52091870806).
  In the separate metal2vulkan runtime suite, 427 tests passed,
  two were ignored and one failed. The
  `one_path` source check flagged the Qualcomm and Arm driver checks
  and the [shader dump option](../gpu/README.md). The fork and
  upstream used the same metal2vulkan patch series.
- On the synthetic 1,600-job launchd cache, `BenchmarkWarmLaunchd` went
  from 3,726,502 bytes and 28,929 allocations to 405,966 bytes and 42
  allocations per operation in a 100-iteration repeat. It measures the
  warm configuration check alone. It excludes firmware extraction,
  boot and application launch.
- In four 100-iteration runs of `BenchmarkRefreshPhoneRegistry` with
  384 simulated peripherals on Linux, the warm firmware check went
  from 36,306 to 5,041 allocations and from about 2.12 MB to 0.64 MB
  per refresh. The full registry reader still handles migrations. The
  warm reader checks the complete input for decoding errors and
  retains just the fields used for the repair decision. This measures
  one startup step on a host CPU.

## Camera recovery

On the 8 GB Galaxy S23 Ultra, **High-resolution camera photos** can now
try a separate 4:3 JPEG up to 2048 × 1536. It is off by default. The
Camera2 format must also appear in the regular YUV size list. The host
needs at least 2 GiB available and 1 GiB above Android's low-memory
threshold. The preview is reused if the pair fails or memory is tight.
The smaller profile still limits video to 30 fps. Android 16 and 17
Robolectric checks with simulated memory and Camera2 formats selected
1440 × 1080 by default, 2048 × 1536 when enabled, and 1440 × 1080 after a
memory warning. The 12 GB profile retained its 4032 × 3024 burst option.
These sizes depend on the actual camera and current display mode.

The [JPEG path](https://github.com/shahrdazri-ctrl/iDroid/commit/39ae565b)
rotates and scales 32 rows at a time. At 4096 × 3072 its additional ARGB
bitmap needs 512 KiB instead of 48 MiB. The source bitmap and NV12 output
still require separate storage. All eight EXIF orientations were compared
against a full-frame reference on Android, including partial final strips.

The [Android 16 software camera run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51964829872/job/160669221664)
used the APK's CameraLink with a separate test-only foreground activity.
Both front and rear emulator cameras sent varying NV12 preview pixels,
one still image and a second capture across pause and resume. That check
ends at the private socket. In the iPhone run above, Apple's Camera app
reached Photo mode and the provider created the camera device, but no
video start reached the provider.

The [macOS bridge run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51968221570/job/160676869901)
passed single and dual output checks, still images, a 24 Hz limit and
the Core Image control after the simulated Android API was updated to
handle the JPEG decoder worker's shutdown.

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
  offset per entry and two 64 KiB read windows. The central directory
  window can grow once to 131,116 bytes for unusually large names and
  extra fields. Unordered directories still sort by local offset to
  preserve duplicate ordering.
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

The S23 Lab fork uses `macos-26-intel` and Xcode 26.6 for automatic
checks on pushes to `main` after repeated [runner allocation failures](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51966159521).
These runs cross-compile the ARM64 guest, compare with the recorded XNU
reference and cannot publish a release or beta. Use **Run workflow**
without **alternate_mac** for Xcode 27.2 and the live ARM64 Mac comparison.
Set the repository variable `S23_XCODE27` to `true` to use that pool again
for pushes, including signed betas. Release tags keep Xcode 27.2.

The APK job checks the Android package and launcher, signature, ZIP alignment
and final payload. The payload checker verifies ARM64 load segments, required
files, executable names in nine guest bundles and matching graphics wire
versions. The checker can also be run independently.

```sh
python3 scripts/verify-full-apk.py build/apk/idroid.apk
```

In [one emulator run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51982590651/job/160722336549)
an Android system window covered the welcome screen. The reason was
undetermined. The [next signed build](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51983967208/job/160728405323)
used a full installation and kept the intermediate layouts at phone
widths. The iPhone 14 row and Start button appeared twice at FHD+ and
once each at HD+ and QHD+. Start showed the processor and kernel checks.
The same run passed 62 pipe and IPA checks, 32 orientation checks,
synthetic camera and audio reconnect tests, and App Store and TestFlight
link routing. The emulator stopped before any firmware download.

The [build with shader buffer reuse](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51988394193/job/160743486313)
passed the same Android checks at all three resolutions. The downloaded
APK matched its checksum and signing certificate and passed ZIP and
16 KiB load alignment checks for all 15 ARM64 libraries.

In a [later run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51992238614/job/160755409826),
Android System UI stopped responding before the guide check. Running
the guide at the emulator's initial QHD+ size before changing display
settings or testing cameras passed in the
[signed 07bdbfd8 build](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51994791919/job/160762793127).
All three layouts and the return to FHD+ passed, along with the
installer, link, orientation, camera and audio tests. The downloaded
APK passed checksum, signer, payload and 16 KiB alignment checks.

With the shader writer paused, a synthetic burst of 48 one-MiB libraries
retained 48 MiB of payload before `b1d6d0a0` and 15 MiB afterward. The
16 MiB queue budget includes allocation capacity and message size. A
single larger library can still be recorded when the writer is idle.
Overflow leaves the entry eligible for caching the next time it appears.
This test measures queued payload on Linux. Phone memory usage and frame
timing need separate measurements.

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
   track open. Start frames is the reported playback threshold, or the
   buffer size if Android cannot report it. Leading frames is the number
   of silent frames inserted before the most recent burst. Padded clips counts short
   bursts that needed trailing silence to reach that threshold. The
   [Android AudioTrack reference](https://developer.android.com/reference/android/media/AudioTrack#setStartThresholdInFrames(int))
   notes that this value can change when switching devices. Last PCM is
   the age of the latest successful audio write.
   Silence counts as PCM and other apps can feed the same link. A dash
   means no completed audio packet was observed. Sharing includes these
   counters without recording any sound.

At 48 kHz the music setting reserves 576 frames before a typical
480-frame packet. If 1,024 frames are already available in the first
read, 544 of them replace silence. That leaves 32 leading silent frames
(0.67 ms) while keeping 1,056 frames queued. The optimization requires
room for the entire initial queue in half the track. Short reads keep
their normal cushion. After starvation the player restores a 1,200-frame
cushion, subject to track capacity. These figures describe software buffering.
Android controls scheduling privileges and the physical audio route.

In the speaker shutdown test a simulated Android reader paused for
30 ms while the guest ended a 150 ms burst. The reader received
6,672 of 28,800 bytes on the previous link. The link now releases its
listeners and gives the reader up to 200 ms to take queued samples at
EOF. The ARM64 Linux VM and 15 repeated ARM64 user-mode runs received
the entire burst in order. The link also exited with a reader that
never resumed. This protects the end of a stream. It does not resolve
interruptions within a live audio session.

During playback, music mode can now read the whole mix when the output
queue has room. It keeps the short read on crowded tracks and after a
starvation event. A Java replay of 1,000 ready 1,024-frame blocks took
1,000 reads instead of 3,000 for both stereo PCM16 and Float32. Blocks
of 256 or 480 frames still required one read each. Randomly split reads
and partial writes preserved all 51,840,000 bytes across five block sizes.
This counts calls on an in-memory stream. Real socket reads may be partial.

An ARM64 Linux test counted Linux `SO_TYPE` calls inside the guest
write path's descriptor check. Before recording a new bridge's type,
1,024 checks each on a stream, a record socket and a pipe needed 3,072
queries. With the existing descriptor cache populated at open time,
the same checks needed none. Each closed descriptor number was then
reused for a Unix datagram and classified correctly. The socket suite,
speaker reconnection test and file descriptor suite passed in the same
VM. This measures avoided system calls. Playback latency still requires
a device measurement.

In the [three-boot audio comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52009532433/job/160815230502)
the test app requested a 256-frame buffer on the third launch. iOS
reported 256 frames at 48 kHz with 7 ms output latency. The speaker
capture had 518 irregular cycles and missed one of the two independent
tones. That test measured the time between positive zero crossings.
It did not measure silence. The two runs at 1,024 frames had no
irregular cycles. Measurement mode separated
the channels better than the default but produced a quiet signal. These
are software guest results on a shared Linux runner. The Android defaults
do not force a smaller buffer in AVAudioSession.

In the [line output comparison](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/52063317245/job/160985074161),
only the disposable driver changed its terminal and transport labels.
The default mix still showed 2.1 and 4.1 dB of separation. Measurement
mode at 1,024 frames again separated the two tones but peaked at
−54.7 dBFS on the left. The 256-frame pass had five silent intervals,
the longest 58.25 ms. The shipping driver keeps its original route.
The same session reached the Apple Account identifier field in
Settings and the registration age question. No data was entered.

When background playback keeps the speaker connection alive, returning
from Settings reconnects it. AudioLink now refreshes the pitch and start
buffer policy on that connection, while retaining music statistics
through a reconnect in the same mode. Restart iOS after changing
recording settings to refresh the microphone route too.

The [Android 16 playback run](https://github.com/shahrdazri-ctrl/iDroid/actions/runs/51969907450/job/160683686434)
verified silent short-buffer drain and transitions into, within and out of
music mode on the same speaker worker. It used the Android emulator's
AudioTrack implementation. It did not run GarageBand or measure audible
quality or latency on a Galaxy.
