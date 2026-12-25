# NodeHost 0.4.0 device test results

Tests ran on 25 December 2026 on a physical Xiaomi POCO X4 Pro 5G (2201116PI), Android 13/API 33, ARM64, with 4 KiB pages over USB ADB. The starting app was 0.3.0, version code 3. The 0.4.0 debug APK uses version code 4 and was installed in place with `adb install -r`. No app data was cleared. The three original project IDs, stored configuration hashes and source `package.json` hashes matched after installation. Destructive tests used disposable fixtures. Final comparison found exactly the original three project records after fixture cleanup. An Android process listing showed no NodeHost launcher, Node executable or cloudflared child after the tests.

| Area | Status | Observation |
|---|---|---|
| Upgrade | Passed | Three original projects and matching configuration and manifest hashes. Room remains at schema 6. The existing migration fixture checked preservation of project configuration, tunnel ciphertext and database cascades. |
| Node and npm | Passed | Disposable CommonJS, ESM and Express projects reached readiness. npm install and npm ci passed. The advanced suite verified npm arguments, lifecycle handling, child Node execution, profiles, health checks, retry limits, bulk operations, port handling and shutdown. |
| File explorer | Passed in part | The physical file explorer displayed the existing ESM project and file metadata. Flutter widget tests covered nested directory navigation, filtering, selection and creation requests with relative paths. |
| Android Documents | Passed in part | The phone exported a disposable project to a named ZIP in Downloads, whose archive entries were checked from the host. That exact ZIP was picked again and imported into a nested folder, where the explorer showed its files. Multi-document and SAF tree pickers and the Android share receiver remain unverified on this device. |
| File actions, versions, trash | Passed natively | Device instrumentation created files and folders, copied, moved, checked skipped conflicts, trashed and restored an item, and compared and restored a previous version. Physical touch coverage is reported separately where exercised. |
| Scope protection | Passed natively | Tests rejected traversal, absolute paths, unsafe backslashes, symbolic links, recursive symlinks, protected metadata paths, ZIP traversal, ZIP links and duplicate entries. The phone denied creation of the hard-link fixture before NodeHost accessed it. |
| Editor and recovery | Passed in part | Physical ESM editor opened with language indication, line-number rendering and visible keyboard controls. Keyboard input in a disposable JavaScript file produced a draft that the editor recovered after Activity recreation. Save committed the recovered text, and the editor displayed the JavaScript and JSON tabs together. The Flutter test verified draft recovery, edited text and the original revision on a save request. Native device tests verified atomic conflict detection, UTF-8/CRLF preservation and private draft/session persistence. |
| Validation and search | Passed natively | Literal project search returned the expected line numbers. A malformed JSON and JavaScript fixture returned diagnostics. Valid JavaScript containing a top-level throw passed syntax-only validation. Binary, invalid UTF-8 and oversized inputs were rejected. |
| Restart and dependencies | Passed natively | The file suite changed and restored a disposable manifest and observed stale or needs-install state. Two quick saves produced one new server generation. A later watched source change produced one more generation. Advanced coverage included execution history, structured logs and EventChannel sequencing. |
| Background hosting | Partial | The foreground notification appeared, Activity recreation preserved the running child and stop control, and the same PID served requests during 30 seconds with the screen off. An Activity Manager crash closed the origin and exited the child. The script could not find the Start UI action after relaunch, so the restart and force-stop stages remain unverified in this run. |
| Quick Tunnel | Partial | Both initial Quick Tunnel URLs produced external HTTPS responses for the expected disposable origins on the candidate and the final APK. One final-APK attempt timed out waiting for npm install before provisioning. The next attempt passed npm install and npm ci and verified both initial URLs. The replacement connector registered at the edge, but the workstation again could not resolve its hostname (curl exit 6, HTTP 000). The replacement HTTPS, closure and crash-ordering stages remain incomplete. The synthetic invalid named token remained isolated from its local server. |
| Pending baseline verification | Untested | Physical reboot restoration, live named routing, Cloudflare Access visitor policy, the complete replacement-tunnel retry sequence, and execution on a physical 16 KiB Android device. The previous HTTP 429 remains documented in the [v0.3.0 report](Device_Test_Results.md). |

## Representative device timings

On the final APK, native instrumentation returned the first 100 rows of a 1,201-entry directory in 101 ms. A bounded project search of a roughly 250 KiB JavaScript file reached its 500-match cap in 437 ms, including traversal. These are single-run measurements on the connected phone.

## Build, signature and runtime

The debug APK is `build/app/outputs/flutter-apk/app-debug.apk`. The debug APK SHA-256 is `ed0a542712a1d76c2aff8758a692db0a205e4e9ffe5562eda89695220be280e5`. The installed `base.apk` matched the debug APK hash byte for byte. The Android instrumentation APK is `build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk`. Flutter analysis reported Material import deprecation information and no warnings or errors. Five Flutter widget tests and three portable hosting and launcher tests passed.

| Runtime | SHA-256 |
|---|---|
| Node.js 26.13.0 | `16daee8071e298829a2a8a131f6e5ce54c88acaa33d35026039f1056934f90b7` |
| npm 11.6.2 (2,130 files) | `e9bc55c3dcd91a4936fce0879fb5a43e47436b8d39574dc677afca3c4bfd293f` |
| cloudflared 2026.12.2 | `9e4a7fe94c44ec093123f5552f5dafa4dbe5e56a2ca155bfb91a21c021e21aac` |
| Native process-group launcher | `7c020b87f1b14a33ae8b2ffbb9c8f4636026a108f36f06c36d7162e40a812fd4` |

APK assets matched the runtime manifest, including npm Sigstore `__generated__` files. Runtime hashes matched 0.3.0. APK signing, ZIP alignment and 16 KiB ELF LOAD alignment for all five ARM64 libraries passed. The installed device's 4 KiB page size places 16 KiB device execution outside this run.

## Reproduce

```sh
dart format --output=none --set-exit-if-changed lib test/*.dart
flutter analyze --no-pub --no-fatal-infos
flutter test --no-pub
python3 test/host_smoke.py
python3 test/host_launcher.py
flutter build apk --debug --target-platform android-arm64 --no-pub
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
./scripts/verify_cloudflared.sh build/app/outputs/flutter-apk/app-debug.apk
zipalign -c -P 16 4 build/app/outputs/flutter-apk/app-debug.apk
apksigner verify --print-certs build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
(cd android && ./gradlew :app:assembleDebugAndroidTest --offline -Ptarget-platform=android-arm64)
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e suite files com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite advanced com.nodehost.test/com.nodehost.TunnelSmoke
# Optional physical UI fixture. Capture fixtureProjectId from the report.
adb shell am instrument -w -r -e suite files-ui-create com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_background_smoke.py --fixture 'NodeHost disposable file UI fixture' --port 19311
adb shell am instrument -w -r -e suite files-ui-remove -e fixtureId PROJECT_ID com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_tunnel_smoke.py --authorize-fixtures
```
