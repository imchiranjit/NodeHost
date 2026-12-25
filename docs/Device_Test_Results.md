# NodeHost v0.3.0 device test results

Validation ran on 25 December 2026 on a Xiaomi 2201116PI (`peux`), Android 13 (API 33), ARM64, with 4096-byte pages and USB ADB. The starting installation reported NodeHost 0.2.0, version code 2. The verified final ARM64 debug APK was installed with `adb install -r` and the phone reported version 0.3.0, code 3. App data was kept. The debug APK’s SHA-256 is `df4c6f9c6ca0ab9bac0d9c082a5971d5782597dbc481b3d76b0a5eb3bffde4ca`.

The three existing project UUIDs remained visible after the upgrade. SHA-256 of each project’s source `package.json` matched its pre-upgrade value. The original projects were `nodehost-basic` (3000), `nodehost-esm` (3001) and `nodehost-express` (3002). Test imports used separate UUIDs and ports and were removed by the harness. No existing project was removed or reimported.

## Acceptance

| Check | Observed result |
|---|---|
| Upgrade and database | The installed dashboard showed the three original projects. An isolated schema-2→6 migration preserved the project UUID, port, tunnel hostname, access policy and token ciphertext bytes. The migrated synthetic environment entry was encrypted, could be decrypted by the repository, and was removed on deletion of the synthetic project. |
| Node/npm compatibility | CommonJS, ESM and Express returned the expected local responses. Both npm install and npm ci completed successfully. npm start and a custom script preserved literal arguments and exposed the expected npm lifecycle environment. A Node child command resolved the APK executable and returned the expected result. |
| Crash and restart | A crash-once fixture reached RUNNING and served after a new generation. A continuously crashing fixture exhausted two retries with three distinct runs. Stopping during backoff prevented another launch. |
| Port and shutdown | A managed duplicate port returned a bulk partial failure. A socket that occupied an unrelated port was left open. Direct and npm stop succeeded. A SIGTERM-ignoring fixture exited with code 137 after its configured grace. Native host tests separately checked descendant shutdown and abrupt parent death. |
| Health | A delayed local HTTP server reached readiness, became UNHEALTHY after its test endpoint returned 503, then recovered to RUNNING when it returned 204 again. |
| History and secrets | Runs contained the expected exit codes, restart count and diagnostic launcher PID. The environment test passed a synthetic secret to the Node fixture, masked it in profile snapshots, excluded it from export, and retained a redacted log marker. |
| Dependencies | A modified lockfile and a removed node_modules directory made dependency status stale. The suite cancelled a real npm process and observed CANCELLED. Both real npm install paths completed in the connector suite. |
| Runtime and logs | The device verified the packaged runtime, extracted npm and completed the npm/Sigstore module smoke test. An isolated cache copy failed verification after corruption and deletion, then passed after repair. Sustained stdout and stderr rotated under the configured byte limit. The test checks fresh markers after the burst because bounded retention can age out an entire stream from one burst. |
| Event stream | The Android sink received increasing sequences on the main looper and requested a snapshot after resubscription. Flutter widget tests covered a sequence gap and reconnect. A recreated physical Activity reported the still-running server and successfully stopped it. |
| Quick Tunnels | Two harmless fixtures were publicly reachable with HTTPS, and workstation responses matched the expected origin ports and PIDs. Restarting one connector produced a new URL without restarting its origin or interrupting the other connector. Closed URLs returned HTTP 502 and 530. A second run killed the verified Express fixture PID while the tunnel was active. The connector was stopped and its URL cleared before the server published FAILED. The first final-APK rerun verified both initial origins, then the workstation got HTTP 000 while checking a newly restarted connector’s URL. The bounded retry again verified both initial origins. Cloudflare then returned HTTP 429 when provisioning the replacement connector, so a complete public restart sequence on the final APK remains externally blocked. The preceding candidate passed the full restart, independent stop, crash-ordering and closure sequence. Synthetic named credentials reached the parser, were rejected, and left the local server available. |
| Background and screen off | Android reported foreground notification ID 1147. The same child served three requests during a 30-second interval in which the device reported asleep and non-interactive. Android’s app-crash command closed the origin and the old worker exited. A subsequent start used a new worker PID. Force-stop left the origin closed after the Activity was reopened. This was a short USB-powered test. |
| Boot project selection | A user-initiated restoration job honored a synthetic project’s delay and opt-in, left an unselected fixture stopped, and did not create a connector. A real reboot was not authorized for this run. |

## Validation commands

```sh
dart format --output=none --set-exit-if-changed lib test/dashboard_test.dart
flutter analyze --no-pub --no-fatal-infos
flutter test --no-pub
python3 test/host_smoke.py
python3 test/host_launcher.py
flutter build apk --debug --target-platform android-arm64 --no-pub
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
./scripts/verify_cloudflared.sh build/app/outputs/flutter-apk/app-debug.apk
zipalign -c -P 16 4 build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
(cd android && ./gradlew :app:assembleDebugAndroidTest --offline)
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e suite advanced com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_tunnel_smoke.py --authorize-fixtures
python3 test/android_background_smoke.py
```

Flutter reported informational Material import deprecations with the installed SDK and no analyzer warnings or errors. Three Flutter widget tests passed, including a compact/wide and large-text layout check in light and dark themes. The Gradle build used the Android Studio JDK and reported existing Android Gradle Plugin and Kotlin plugin deprecations.

## Runtime checksums

| Artifact | SHA-256 |
|---|---|
| Node.js 26.13.0 | `16daee8071e298829a2a8a131f6e5ce54c88acaa33d35026039f1056934f90b7` |
| npm 11.6.2, 2,130 assets | `e9bc55c3dcd91a4936fce0879fb5a43e47436b8d39574dc677afca3c4bfd293f` |
| cloudflared 2026.12.2 | `9e4a7fe94c44ec093123f5552f5dafa4dbe5e56a2ca155bfb91a21c021e21aac` |
| Native process-group launcher | `7c020b87f1b14a33ae8b2ffbb9c8f4636026a108f36f06c36d7162e40a812fd4` |

Node.js, npm, and cloudflared matched the v0.2.0 baseline. The launcher changed from `c9f3fd2b6b772f3f0dc7211e81f01be0cad95f53e153441b0a4ee371e428c856` to support private pipe shutdown, configurable group grace, and diagnostic PID reporting. An independent rebuild with NDK 28.2.13676358 for API 29 reproduced the launcher byte-for-byte. The APK archive, manifest hashes, `__generated__` files, native ELF LOAD alignment and APK ZIP alignment were checked.

## Pending verification

Physical reboot, live named routing, Cloudflare Access visitor policy enforcement, and execution on a physical 16 KiB Android device are pending. The v0.2.0 network-loss, reconnection and mobile-data tests are documented in [Implementation Status](Implementation_Status.md). This release did not repeat that network-toggle sequence. Long-duration standby or OEM battery behavior and TalkBack interaction were outside this test run.
