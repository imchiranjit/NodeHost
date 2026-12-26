# NodeHost 0.7.0 physical-device acceptance

The test device is a Xiaomi 2201116PI with Android 13, API 33, ARM64, and a 4 KiB kernel page size. Terminal instrumentation used a disposable project and synthetic stdin. The upgrade workflow used `adb install -r`.

## Data preservation

The durable pre-upgrade and post-upgrade fingerprints matched all three original project IDs and configuration rows, all 605 source-file hashes, all 8,521 extracted npm file hashes and Room schema 8. Node.js, the existing launcher, cloudflared and the packaged npm distribution retained their previous checksums. The upgrade preserved Android application data.

## Physical terminal measurements

The instrumented terminal integration run passed. It exercised the app-owned shell and Node process identities, independent PTYs, genuine Node.js v26.13.0 REPL with multiline evaluation, npm v11.6.2 through both the shell and direct presets, compatible scripts with spaced and punctuation-containing arguments, offline `npm install` and `npm ci`, the managed package operation, mutation-lock contention, tracked manifest changes, direct entrypoint arguments and exit status, hidden input, Ctrl+C and Ctrl+D, `stty` resizing, monitoring, and observed process cleanup.

| Measure | Physical result |
|---|---|
| Ctrl+C to usable shell | 34 ms in final app instrumentation and 48.7 ms in the final separate ADB broker probe |
| Idle shell CPU and RSS | 1.85% of one core in the sampled interval and 3,346,432 bytes RSS |
| Output fixture CPU | 37.2% of one core over the sampled interval |
| Bounded output | 528,399 stream bytes in 2,405 ms with 65,536 retained bytes |
| Concurrent managed HTTP server | Median of seven requests was 2.63 ms before output and 1.99 ms during output |

These observations describe one short fixture on one device. They include launch and exit time in the output duration. There was no sustained or thermal-stress benchmark.

## Acceptance checklist

| # | Device check | Status and evidence |
|---|---|---|
| 1 | Original projects survive | Passed. All three IDs match |
| 2 | Original configuration and source hashes | Passed. All three configuration rows and 605 source-file hashes match |
| 3 | PTY initializes | Passed. Packaged helper and in-app supervisor |
| 4 | Android shell commands | Passed. Built-ins and Android utilities exercised |
| 5 | Bundled Node version | Passed. v26.13.0 |
| 6 | Bundled npm version | Passed. v11.6.2 |
| 7 | Interactive Node REPL | Passed. TTY readline, multiline evaluation and return to the parent shell |
| 8 | Interactive stdin | Passed. Shell read and raw no-echo fixture |
| 9 | ANSI color rendering | Passed. Green fixture text visible in the portrait console |
| 10 | Unicode across boundaries | Passed. The physical renderer displayed a split accented character, CJK text and emoji |
| 11 | Ctrl+C interrupts foreground command | Passed. Sleep exited with status 130 and shell remained usable |
| 12 | Ctrl+D semantics | Passed. Android shell and Node REPL exited on EOF |
| 13 | Real PTY resize | Passed. `stty` changed from 24 × 80 to 33 × 109 on resize. Gboard layouts measured 25 × 52 in portrait and 3 × 114 in landscape |
| 14 | Landscape and software keyboard | Passed. Gboard was visible and the shell accepted input in both orientations |
| 15 | Multiple independent sessions | Passed. Three simultaneous sessions with an enforced fourth-session limit |
| 16 | Switching tabs preserves state | Partial. Flutter verified preservation of the same renderer and its screen output. Device instrumentation confirmed independent streams |
| 17 | Recreate Activity with live session | Passed. A recreated Activity reattached and accepted input on the original shell PID |
| 18 | Close a terminal without disturbing peers | Passed. Peer shell and managed HTTP origin survived |
| 19 | Explicit cleanup and owned descendants | Passed. Tracked Node child reaped after close |
| 20 | Terminal-run project JavaScript | Passed. Exact arguments and exit status 19 |
| 21 | Compatible terminal npm commands | Passed. Both launch paths, script runtime resolution and offline mutations |
| 22 | Managed dependency operation | Passed on disposable fixture. Full public-registry regression remains separate |
| 23 | External manifest change invalidation | Passed. Dependency state became stale or required reinstallation |
| 24 | Editor drafts preserved | Passed. Existing physical file and editor fixture and Flutter recovery test passed |
| 25 | Monitoring sees terminal process | Passed. Verified PID, CPU and RSS from existing collector |
| 26 | Managed CommonJS, ESM and Express | Passed. All three origins served locally and legacy npm install and ci passed |
| 27 | Cloudflare Tunnel | Partial. The dual-connector run failed at edge SRV lookup. A focused retry registered one QUIC connection and verified public routing |
| 28 | Monitoring charts continue to show data | Partial. Physical UI displayed process measurements and exported actual CPU history. Chart rendering passed Flutter tests |
| 29 | Shutdown leaves no managed processes | Passed. Explicit child cleanup verified and the final process scan found no managed workloads |
| 30 | Force-stop does not restore a live terminal | Passed. Android force-stop ended the shell. The reopened app showed its metadata as interrupted |
| 31 | Terminal control remains local | Passed for the implemented local channel and the focused public fixture. The public `/metrics` request reached its origin handler |
| 32 | Synthetic hidden input stays private | Passed. No echo, automatic history entry, or transcript |
| 33 | Native runtime integrity | Passed. App integrity, both APK manifests, npm asset CRCs and digests, and APK signature |
| 34 | Terminal activity and server response | Passed for three simultaneous sessions and the bounded HTTP and output workloads above |

## Release packaging

The ARM64 debug APK is `build/app/outputs/flutter-apk/app-debug.apk`. Android reported version 0.7.0 and version code 7. The workstation and the installed APK both reported SHA-256 `500e3aea2365cddbc0944692f5405d6f26c86370ae2b203a4735e99584dbfcca`. APK signature, asset ZIP integrity, the npm Sigstore modules, and APK ZIP alignment checks passed.

Both ARM64 terminal PIEs use the Android interpreter `/system/bin/linker64`. All LOAD segments in the two new artifacts are aligned at 16 KiB. Two independent native builds matched Gradle output byte for byte.

| New executable | SHA-256 |
|---|---|
| `libnh_pty.so` | `bab944b4bc9bf012e948ac522a9a327dd458b65f7a0ca71cce98992394d93b3d` |
| `libnh_npm.so` | `0d99d47cc38e9e63e690697cd46cc1a1628171b73e58d7c8bd5e73312206d9f6` |

## Regression suites

All 14 Flutter tests, 14 Kotlin tests, nine host tests, and five packaged Android PTY probes passed. Flutter analysis reported 27 informational Material import and API deprecations, with zero errors or warnings. Physical advanced supervision, file/editor, monitoring, monitoring history, and package manager instrumentation passed. The package suite reached its completion marker after live scoped package discovery and installs, offline and clean-install paths, lock and fingerprint checks, cancellation, and editor draft conflict recovery. The live audit endpoint returned unavailable, so live audit interoperability remains open. On the device, Android Documents exported 10 CSV and 24 JSON CPU-history rows. Activity recreation displayed the same managed server PID and the disposable origin served during a 30-second screen-off window. A separate background script could not obtain a resumed Activity while the device was locked.

## Outstanding verification

A full dual-connector Quick Tunnel rerun, live npm audit, physical reboot restoration, long-duration background relaunch, physical 16 KiB execution, live named Cloudflare routing, Cloudflare Access, and live private registry authentication remain open. Public metrics isolation passed for the focused single-connector fixture. Managed workspace mutations remain read-only. Per-process network traffic, per-tunnel bandwidth and whole-device CPU utilization remain unavailable.

## Reproduce

```sh
python3 scripts/device_baseline.py .verification/v0.7.0-pre-upgrade.json
flutter analyze --no-pub --no-fatal-infos
flutter test --no-pub
python3 test/host_pty.py
(cd android && ./gradlew --offline :app:testDebugUnitTest :app:assembleDebugAndroidTest -Ptarget-platform=android-arm64)
flutter build apk --debug --target-platform android-arm64 --no-pub
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e suite terminal com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/host_pty.py --android
PYTHONDONTWRITEBYTECODE=1 python3 test/android_terminal_ui.py
python3 scripts/device_baseline.py .verification/v0.7.0-post-upgrade.json
```
