# NodeHost 0.6.0 physical-device acceptance

Testing on 26 December 2026 used a Xiaomi 2201116PI, Android 13/API 33, ARM64, with 4 KiB kernel pages. The release workflow uses a debug-signed ARM64 APK installed by USB with adb install -r. Resource tests used disposable projects.

## Data preservation

Two independent pre-upgrade reads produced identical fingerprints. The original installation held three projects, 605 source-tree file hashes including installed dependencies, and Room schema 7. An in-place test build upgraded the database to schema 8. The three project IDs, exact configuration-row hashes, all 605 filesystem hashes and previously extracted npm fingerprints matched. Device application data was retained. The durable device baseline is in the workspace at .verification/v0.5.0-baseline.json. The capture script stores fingerprints and paths. Subsequent verification on the final APK again matched all three original projects and all 605 source-tree files, preserved 6,391 existing extracted npm files, and found no remaining managed launcher, Node or cloudflared processes.

## Observed monitoring

The release monitoring suite verified two concurrent process identities against the live Node PID, a supervised npm process with its job ID, a measured storage scan, symlink containment, scan cancellation, real CPU and RSS changes, V8 heap and event-loop samples, health probes, UID counter deltas, missing per-process network data, real retained CPU data, a sustained warning and acknowledgement, a bounded opt-in resource restart, and manual stop. It also checked disabling sampling.

| Measure | Physical result |
|---|---|
| One-core CPU | 2.66% idle and 66.73% under a bounded CPU workload |
| RSS | 49.85 MiB baseline and 87.16 MiB after bounded allocation |
| Storage | 493,336 apparent bytes for the disposable fixture, including 491,520 bytes in node_modules |
| PSS | 29,621,248 bytes from smaps_rollup, retained between slower observations |
| V8 heap | 5,237,552 bytes used, self-reported |
| Event-loop delay | 86.97 ms p99 during the bounded fixture |
| Health probe | 24 ms sample |
| UID traffic | 4,754 bytes received during the fixture interval |
| Battery and thermal | 58%, thermal status NONE, Wi-Fi |
| Retained CPU observations | 25 raw points, including unavailable first deltas |

The benchmark details and scope appear in [Monitoring performance](Monitoring_Performance.md).

## UI and connector checks

Android Documents exported five measured CPU-history rows in CSV and eight in JSON. The priority of unavailable CPU during the initial observation and the project Monitor layout were inspected on the phone. After an Activity recreation, the new Flutter screen displayed the same managed server PID. On a focused retry, the disposable origin served three requests through a 30-second screen-off window with the same PID. This is a short screen-off observation.

The focused connector test observed cloudflared 2026.12.2 with one registered QUIC connection and real zero-valued request, error and in-flight measurements in the idle sampling window. Per-tunnel bandwidth remained unavailable. The connector closed with the supervised fixture.

The full Quick Tunnel regression passed on the same physical device earlier in this release cycle. The CommonJS, ESM and Express origins served locally, legacy npm install and npm ci passed, initial and replacement public HTTPS endpoints matched the disposable origins, and stopped endpoints returned HTTP 502. A release rerun timed out while waiting for public verification of one of two registered connectors. On the final retry, both connectors received an HTTP client deadline while requesting Quick Tunnel provisioning. CommonJS, ESM and Express started locally and legacy npm install and npm ci completed again. The focused final connector test measured the loopback endpoint and did not independently verify its public /metrics probe. The configured metrics bind remains loopback-only and the public origin targets the configured project port.

## Runtime and build verification

The ARM64 debug APK is build/app/outputs/flutter-apk/app-debug.apk. Android reported version 0.6.0, version code 6 and schema 8. The local and installed APK SHA-256 matched at 2971224b1946c23c126509ab8575683ba67360251f5d6c4ddb877a8945254c3a. APK signature, runtime asset manifest, the npm Sigstore generated modules, 16 KiB ZIP alignment and 16 KiB ELF LOAD alignment passed. The Android device uses 4 KiB kernel pages.

| Component | SHA-256 |
|---|---|
| Node.js | 16daee8071e298829a2a8a131f6e5ce54c88acaa33d35026039f1056934f90b7 |
| npm, 2,130 packaged files | e9bc55c3dcd91a4936fce0879fb5a43e47436b8d39574dc677afca3c4bfd293f |
| cloudflared | 9e4a7fe94c44ec093123f5552f5dafa4dbe5e56a2ca155bfb91a21c021e21aac |
| Launcher, pre-upgrade | 7c020b87f1b14a33ae8b2ffbb9c8f4636026a108f36f06c36d7162e40a812fd4 |
| Launcher, v0.6.0 | d27bb1f5033567a26a3463c27ef1295f1a5aae03d35f1025444a1babd565b2ae |

Only the launcher changed among the three staged native runtime executables. The NDK rebuild adds the requested launch and child PID diagnostic records required by the Android API's process identity constraints. Existing process-group shutdown and variant-specific launch behavior passed host and physical supervisor tests. The cooperative preload is covered by the APK manifest and content-addressed on extraction. Its SHA-256 is 18879e38d4a079dbc8e00768ef446d0ee38a2497abd040e80a45caef33a730e2.

## Regression suites

- Flutter formatting completed with no changes required. Flutter analysis finished with 24 informational Material import deprecations and no warnings or errors. All 10 Flutter tests passed.
- All 12 Kotlin tests, both npm host adapter tests, both launcher tests, and the host independent-server smoke test passed.
- Final Android instrumentation passed the supervisor and file/editor suites. The file fixture's 1,201-entry directory returned its first page in 120 ms and the bounded 250 KiB text search completed in 363 ms.
- The isolated Android Room test passed expiration for all three tiers and confirmed that clearing resource metrics preserves a project and alert record.
- Package retries passed request validation, workspace policy, real registry discovery, scoped and optional installs, dependency tree and explain, updates, cached offline installation, public audit, cache checks and manifest recovery. The final retry reached the online clean install after clearing the cache and received npm EIDLETIMEOUT for registry.npmjs.org:443. An earlier attempt also reported an unreadable public HTTPS registry response. The full package suite remains incomplete on this release device.

## Remaining interoperability verification

Live private registry authentication, physical reboot restoration, live named Cloudflare routing, Cloudflare Access, sustained background relaunch, and a physical 16 KiB Android device remain outstanding. Workspace package mutations remain read-only. Per-process bandwidth, per-tunnel bandwidth, protected process information and precise whole-device CPU are unavailable.

## Reproduce

```sh
mkdir -p .verification
python3 scripts/device_baseline.py .verification/pre-upgrade.json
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
apksigner verify --print-certs build/app/outputs/flutter-apk/app-debug.apk
zipalign -c -P 16 4 build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e suite monitoring com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite monitoring-history com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_monitoring_ui.py
adb shell am instrument -w -r -e suite monitoring-tunnel -e public authorized-fixtures com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite advanced com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite files com.nodehost.test/com.nodehost.TunnelSmoke
adb shell am instrument -w -r -e suite packages com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_tunnel_smoke.py --authorize-fixtures --check-monitoring
python3 scripts/device_baseline.py .verification/post-upgrade.json
```

Run physical suites sequentially on a connected, unlocked debug device. The Quick Tunnel suites expose only their disposable fixture origins. The UI script exercises Android Documents and turns the display off for a short interval. Keep fingerprints and device logs in the workspace's ignored verification directory.
