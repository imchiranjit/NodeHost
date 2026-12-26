# NodeHost 0.5.0 device test results

Validation ran on 25–26 December 2026 using a physical Xiaomi 2201116PI over USB ADB. The phone runs Android 13/API 33 on ARM64 with 4 KiB kernel pages. The starting installation was 0.4.0, version code 4, with three imported projects. The final APK was installed in place with `adb install -r`. The phone reported version 0.5.0, code 5, and Room schema 7. Test mutations used disposable projects. No app data was cleared.

## Package manager acceptance

| Area | Status | Observed result |
|---|---|---|
| Real registry discovery and metadata | Passed | The final-device package suite passed. npm search returned Express. Scoped metadata resolved `@types/node@24.0.0`, and an Express semver range resolved to a matching release. Metadata size fallback was exercised during development. |
| Install and actual filesystem state | Passed | The fixture installed an exact production version, a scoped development dependency, an optional dependency and a peer dependency. The declared, installed and lockfile results were verified. |
| Updates and uninstall | Passed | Real `npm outdated` reported a wanted update. `npm update` advanced the installed package and lockfile and retained the declared range. Uninstall removed the selected direct declaration. |
| Dependency tree and explain | Passed | The installed tree contained the scoped package. npm explained why the selected production dependency existed. |
| Validation and compatibility | Passed in part | Invalid names, registry URLs, imported npm overrides, malformed manifests and workspace mutation were rejected. The real `fsevents` metadata produced an Android platform advisory. Host tests covered an incompatible engine range. Native addon execution was outside this test. |
| Audit | Passed | Public npm audit returned a supported clean report for the disposable fixture. Synthetic advisory JSON separately covered exit 1 with vulnerabilities and an unavailable service. No vulnerable fixture was publicly exposed. |
| Offline, cache and recovery | Passed | Cached `npm ci --offline` succeeded. Cache verification and cleanup ran. The subsequent explicit offline reinstall reported a cache miss and left dependencies failed until recovery and a verified reinstall. Manifest restoration left dependency state stale. |
| Lifecycle and cancellation | Passed | A harmless project script was disabled by default. After project trust and operation opt-in, the script ran through the bundled Android shell and Node. Cancellation stopped the live lifecycle child and a subsequent clean install passed. |
| Server coordination and editor drafts | Passed | An active server rejected package mutation without stop consent. The authorized mutation stopped the server and left it stopped. The draft stayed in private recovery and an old revision failed its save. The resulting dependency fingerprint was recorded. |
| Registry credentials | Passed in part | A synthetic token was encrypted in Room, masked in settings and explicitly revealed. Replacing the configured origin detached the old token. Logs and history omitted it. Host transport tests verified exact scoped routing, header stripping, TLS enforcement and redirect rejection. Live private registry authentication remains untested. |
| Physical graphical flow | Passed | The package manager opened on the phone. Searching for picocolors returned real metadata and a README. The version picker selected 1.1.1, and the confirmed installation reached Completed. The disposable manifest declared `^1.1.1` and its installed module reported `1.1.1`. Flutter widget tests covered discovery debounce, stop consent and job output. |
| Short background and restart | Passed in two runs | The hosting notification appeared, a recreated Activity controlled the same server, and the same child served three probes with the screen off for 30 seconds. The original harness could not locate Start after the app crash. A targeted retry confirmed that the crash closed the origin, an explicit Activity reset and manual start created a new child, and force-stop closed the port and left it closed when the app reopened. |
| Quick Tunnels and legacy hosting | Passed | The disposable CommonJS, ESM and Express projects served local responses after both legacy npm install paths passed. Public HTTPS matched the initial and replacement origins. Both stopped URLs returned HTTP 502. The connector closed before the crashed origin published its terminal state. A synthetic named token was rejected while the local server remained available. |
| Existing supervisor and files | Passed | The final APK passed supervisor, npm script, migration, environment, crash recovery, health, event-stream and file/editor instrumentation. A 1,201-entry directory returned its first page in 119 ms. A 250 KiB text search reached the 500-result cap in 512 ms. |

## Data preservation

The upgraded installation contained the three original CommonJS, ESM and Express projects. All three project IDs and configuration hashes and all seven original source-file hashes matched across the final device verification. No launcher, Node or cloudflared processes or temporary npm session files remained after cleanup. The temporary pre-upgrade hash snapshot from 25 December was unavailable after resuming, so this report distinguishes original-project presence from the repeatable post-upgrade comparisons.

## Build and verification

The final ARM64 debug APK is `build/app/outputs/flutter-apk/app-debug.apk`. The local and installed APK SHA-256 matched at `b26e8ff6716f4bf8f90b0803653ceb3d1c9bca7a62c18bedb1150607c4d03e1a`. APK signing, asset integrity, npm’s underscore-prefixed files, 16 KiB ZIP alignment and 16 KiB ELF LOAD alignment on all five packaged libraries passed. All seven Flutter tests, four Kotlin JUnit tests, two npm adapter tests and three existing host launcher/hosting tests passed during final build verification. Flutter analysis reported 20 informational Material import deprecations and no errors or warnings.

Runtime SHA-256 values match 0.4.0.

| Runtime | SHA-256 |
|---|---|
| Node.js 26.13.0 | `16daee8071e298829a2a8a131f6e5ce54c88acaa33d35026039f1056934f90b7` |
| npm 11.6.2, 2,130 files | `e9bc55c3dcd91a4936fce0879fb5a43e47436b8d39574dc677afca3c4bfd293f` |
| cloudflared 2026.12.2 | `9e4a7fe94c44ec093123f5552f5dafa4dbe5e56a2ca155bfb91a21c021e21aac` |
| Process-group launcher | `7c020b87f1b14a33ae8b2ffbb9c8f4636026a108f36f06c36d7162e40a812fd4` |

## Reproduce

```sh
dart format --output=none --set-exit-if-changed lib test/*.dart
flutter analyze --no-pub --no-fatal-infos
flutter test --no-pub
node --test test/npm_runner_test.cjs
python3 test/host_smoke.py
python3 test/host_launcher.py
flutter build apk --debug --target-platform android-arm64 --no-pub
(cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebugAndroidTest --offline -Ptarget-platform=android-arm64)
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
./scripts/verify_cloudflared.sh build/app/outputs/flutter-apk/app-debug.apk
zipalign -c -P 16 4 build/app/outputs/flutter-apk/app-debug.apk
apksigner verify --print-certs build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e suite packages com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite advanced com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite files com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_tunnel_smoke.py --authorize-fixtures
```

Physical reboot restoration, live named tunnel routing, Cloudflare Access, long-duration background relaunch and a physical 16 KiB Android device remain unverified. One complete Quick Tunnel replacement passed on 0.5.0. Longer-term DNS reliability remains unverified. The previous replacement DNS failures and HTTP 429 are documented in the [0.4.0 report](Device_Test_Results_V0.4.0.md) and [0.3.0 report](Device_Test_Results.md).
