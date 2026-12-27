<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Galaxy S23 Ultra: Apple services, TestFlight, GarageBand, and extensions

This note documents what the `S23 Lab` (`dev.shahrdazri.s23lab`) build provides out of the box
on Samsung Galaxy S23 Ultra (`SM-S918*` / `dm3q` / `SC-52D` / `SCG20`), what stays governed by
Apple's servers or FairPlay DRM, and how to verify each layer cleanly.

## S23 Ultra defaults and safe upgrades

- **Side-by-side package identity:** `dev.shahrdazri.s23lab` installs alongside upstream
  `dev.idroid.panel` without authority conflicts. Upgrading `S23 Lab` in place preserves the iOS
  Data volume, sideloaded IPAs, and `/var/jb` packages; `fwprep` re-prunes `launchd.plist` from
  `launchd.plist.orig` automatically when `launchdPruneVersion` advances.
- **GPU & display:** Snapdragon 8 Gen 2 / Adreno 740 automatically selects Mesa Turnip in
  **Safe (No UBWC)** mode with adaptive 60–120 Hz display pacing. `DisplayLink` now falls back
  from `SurfaceView.getSurfaceControl()` to an `ANativeWindow` host layer and retries on
  `surfaceChanged()` so returning from Android Home, Recents, or package installers does not
  stall frame delivery.

## Network and DNS inside iOS

- **Android Private DNS (DoT/DoH):** `NetworkLink` detects Private DNS and leaves
  `net.idroid.dns4` empty so iOS resolves through Android's system resolver without bypassing it.
- **Standard DNS:** `idroid-dns` answers `A`/`AAAA` through Android's resolver and forwards
  non-local `SRV`/`TXT`/`CNAME`/`HTTPS` UDP queries on `127.0.0.1:53` to the host IPv4
  nameserver (`net.idroid.dns4`) with a bounded 1.5 s timeout.
- **IPv6 & QUIC:** `idroid-dns` drains initial `necp` state on startup to avoid cold-boot IPv6
  blind windows, and `ikernel` suppresses UDP port 443 QUIC for `com.apple.WebKit.Networking`
  over both IPv4 and IPv6 so Safari and WebKit sheets fall back cleanly to TCP/TLS.

## Apple Account, App Store, and TestFlight

- **What stock `S23 Lab` handles:**
  - Account, store, and push daemons (`akd`, `appleaccountd`, `amsaccountsd`, `appstored`,
    `itunesstored`, `nsurlsessiond`, `storekitd`, `apsd`, `adid`, `cdpd`, `installd`,
    `installcoordinationd`, `mobileactivationd`) stay registered on demand with extended 60 s
    jetsam idle grace so two-factor prompts and store downloads are not prematurely reaped.
  - Android shares and browser links accept `https://`, `itms-apps://`, `itms-appss://`
    (`apps.apple.com`, `itunes.apple.com`), and `https://` / `itms-beta://`
    (`testflight.apple.com/join/<code>`). When TestFlight is installed in iOS, join links open
    directly via `itms-beta://` before falling back to HTTPS.
  - **Check Apple services** (`Quick actions → Apple Account and apps → Check Apple services`)
    verifies `AuthenticationServicesAgent`, App Store / TestFlight registrations, TLS to
    account and store endpoints, `NWPath`/route health, and installed `/var/jb` extension counts.
- **Clean-room & FairPlay boundaries:**
  - Stock `ikernel` (`kernel/macho.h`) returns `EAUTH` (`80`) for FairPlay-encrypted App Store
    and TestFlight binaries (`LC_ENCRYPTION_INFO_64` with `cryptid != 0`). `S23 Lab` does not
    ship DRM decryption, Apple keys, or device attestation bypasses.
  - Unencrypted developer/test IPAs install and run directly via **Install an IPA** or AirDrop/Share.
- **Extension compatibility (`/var/jb` & Irisin):**
  - Turn on **Settings → Device → Package manager (Irisin)** and (if needed) **Tweak injection**.
  - `fwprep` supports `/var/jb/Library/LaunchDaemons`, `/var/jb/Library/idroid/IOKitServices`,
    `/var/jb/usr/lib/TweakInject`, and `tweak-daemons` while allowing package daemons to cleanly
    supersede optional fork-only account client jobs without breaking warm `.launchd.checked` boots
    or upstream core system services.

## GarageBand audio readiness

- `guest/audio/idroid_audio.c` advertises `kAudioDevicePropertyBufferFrameSize` (settable),
  `kAudioDevicePropertyBufferFrameSizeRange` (`64–4096`), `kAudioDevicePropertyClockIsStable`,
  and a 128-frame (~2.67 ms) safety offset on iOS so 256-frame CoreAudio sessions do not suffer
  `audiomxd` deadline overloads.
- `kernel/hostlink.cpp` raises speaker socketpair buffers to 256 KiB and drains queued cycles per
  `poll()` wakeup; `AudioLink.java` falls back cleanly from `PERFORMANCE_MODE_LOW_LATENCY` to
  `PERFORMANCE_MODE_NONE` if Bluetooth or USB audio returns an uninitialized `AudioTrack`.
- Note on stereo separation: iOS's built-in `"Speaker"` AudioUnit applies crossfeed in default
  audio sessions; Measurement mode (`AVAudioSessionModeMeasurement`) and Bluetooth/USB output
  preserve full L/R separation.

## FaceTime readiness

- `com.apple.telephonyutilities.callservicesd`, `com.apple.StatusKitAgent`,
  `com.apple.sociallayerd`, `com.apple.cmfsyncagent`, `com.apple.communicationtrustd`, and
  `com.apple.transparencyd` are restored strictly on demand (no boot/periodic triggers; cellular
  baseband daemons such as `CommCenter` remain disabled).
- Native FaceTime registration still depends on Apple IDS/APNs server acceptance. When native
  FaceTime activation is declined by Apple, FaceTime call links remain joinable directly in iOS
  Safari.
