<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Reproducing an IPA launch failure

Use an unencrypted build supplied by its developer. Keep the exact app version,
iDroid commit, guest version, device, renderer, and optional tweak configuration
constant across comparisons. Test a clean configuration separately if possible.
Do not delete an existing app or its data to reproduce a failure.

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
| WATCHDOG | A termination was requested. Check whether startup was waiting on IPC, rendering or a service. |
| MEMORY, GUEST or HOST | MEMORY records guest memory pressure. HOST 9 alone does not identify the sender. |
| MAPPED with no further events | Check for an interactive frame. Compare CPU and GPU separately on supported devices and inspect gpu-host.log. |

Run `scripts/triage-log.sh ikernel.log` on a local copy for additional context.
Registration, loader mapping, and a working UI are distinct milestones.

## Controlled test app

On a Mac with Xcode run `python3 scripts/ipa-smoke.py --build`. This builds two
unencrypted test IPAs in `build/sideload/`. Runner loads its build number from an
embedded library via a relative symlink. It writes only test results in its own
Documents directory. Use an isolated test guest with no existing LaunchProbe data.

1. Install LaunchProbe-1.ipa. Open it, confirm **Build 1 · Run 1**, tap once,
   keep it foregrounded and tap again after 30 seconds. Check for **Late tap recorded**.
2. Quit LaunchProbe from the guest app switcher. Reopen it, verify **Build 1 · Run 2**,
   and repeat both taps and the wait.
3. Quit it again. Update in place to LaunchProbe-2.ipa. Verify **Build 2 · Run 3** and
   repeat both taps and the wait. A reset run count indicates lost state.
4. Export LaunchTrials.json from LaunchProbe in the guest Files app. Run
   `python3 scripts/ipa-smoke.py --check LaunchTrials.json`. The check requires all
   three runs in order, the expected library versions, and a late interaction.
   The timer is elapsed uptime. Keep the app visible for the entire trial.

Repeat on an independent guest using another file provider. Exercise the CLI via
`scripts/install-ipa.sh` on a development device as described in development.md.
Make a separate negative update by removing the library from a **copy** of build 2.
Confirm that validation fails before replacement and that the prior app and data
remain available. The guest tests `ipaimage` and `installtxn` cover image validation
and transaction recovery.

## Comparing real applications

Use the same cohort on both revisions. Include UIKit, SwiftUI, Flutter, React Native,
Unity, WebKit, Metal, an app with extensions, and the original failing builds.
Record three cold trials per build and repeat after an update. Track each stage
independently, including rejected packages. Count a working launch only after a
visible first screen, interaction and continued responsiveness. Compare results per
app before calculating any overall rate. This fixture cannot measure third-party
compatibility on its own.
