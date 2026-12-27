# NodeHost 0.8.0 device acceptance

Testing ran on 27 December 2026 on a physical Xiaomi 2201116PI with Android 13/API 33, ARM64 and 4 KiB pages over USB ADB. The starting installation was NodeHost 0.7.0, version code 7. NodeHost 0.8.0, version code 8, was installed in place with `adb install -r`. The fixtures were disposable. Android app data was retained.

## Data and runtime preservation

The durable baseline is `.verification/v0.8.0-pre-upgrade.json`. It matched the prior verified baseline before development. Captures after the runtime probe, the integrated Git suite and the final release regressions verified the three original project IDs and configuration hashes, all 605 source-file hashes and all 8,521 extracted npm file hashes. Room migrated from schema 8 to 9. The final ADB process scan found zero orphaned managed processes. Existing Node.js 26.13.0, npm 11.6.2, cloudflared 2026.12.2, launcher and terminal executable hashes matched. Git added two native artifacts.

| New artifact | SHA-256 |
| --- | --- |
| Git executable | `e8224236ca31105523a7843ba075bd47ea3a82211ddd60e8be5a047a4f71e6fe` |
| HTTPS transport helper | `a9cfbdf348648907803280a1137385076725d558b7570046ed64d9650b2a41d6` |

## Git acceptance

| Check | Status | Evidence |
| --- | --- | --- |
| Packaged Android Git | Passed | AArch64 Git 2.56.1 reported the pinned source commit. Init, commit, switch, public shallow Express clone and fetch worked under the app UID. |
| Managed repository import | Passed | Managed HTTPS cloned Express, produced a staged import, registered a disposable project, fetched its remote, and removed the staging record. The imported application stayed stopped. |
| Index, diffs and history | Passed | The instrumentation checked NUL-delimited status for a filename containing spaces, CJK, a tab and a newline. It staged, unstaged and committed changes with the intended author, checked staged and unstaged patches, and read historical files and changed paths. |
| Branch, conflicts and stash | Passed | Created and switched local branches, refused a dirty switch by default, preserved a private draft, inspected current and incoming conflict objects, accepted the intended side, continued the merge and popped a stash. |
| Physical graphical flow | Passed in part | The handset displayed the project branch, a file with both index and worktree changes, a Unicode untracked filename, and its line-numbered worktree diff. The wide side-by-side view and staging selection passed Flutter widget tests. Physical wide layout and TalkBack remain untested. |
| Fetch, pull and push | Partial | Managed public HTTPS fetch passed. The installed Android CLI passed clone, fetch, fast-forward pull and push against an app-private bare remote. Live managed HTTPS write transport still needs a disposable remote and authorized credentials. |
| Host lifecycle and deployment | Passed in part | A worktree switch required consent to stop its running server. A pinned remote-tracking revision on a disposable fixture reached server readiness after an approved update. A second update changed dependency inputs and removed the configured entrypoint. The recorded deployment failed and left the server stopped. The fixture seeded a local tracking reference for deployment. |
| Cancellation and process identity | Passed | A held TLS connection kept a managed Git fetch active. Monitoring exposed the associated Git process identity. Cancellation ended the process and cleared its target. A separate interrupted shallow clone removed its partial staging directory before registration. Per-Git network attribution is unavailable. |
| GitHub and credential scope | Partial | Public REST repository discovery passed. Synthetic credentials were encrypted, masked and scoped to the selected URL. The fixture confirmed header selection for the authorized scope and rejected a different host. Live GitHub token connection, private clone, repository creation and account-based push remain untested. |
| Transport boundary | Passed in part | Managed SSH was rejected. Hosted public HTTPS passed with Android CAs. Tests covered unsupported URLs and external Git metadata. SSH remains unsupported. |

A status query took 484 ms on one disposable fixture during the final-device suite. This is one observation on a small repository. It includes Git subprocess and metadata validation overhead.

## Regression and release checks

- All 17 Flutter tests and all 21 Kotlin tests passed. Flutter analysis returned informational deprecations with no warnings or errors.
- Twelve portable host checks passed, including the three Git contract tests. All five packaged Android PTY probes passed.
- The advanced supervisor suite passed migration from an isolated schema-2 database through schema 9, with encrypted data and cascade checks. It also passed runtime integrity, launch profiles, restarts, health, port reservation and EventChannel reconciliation.
- Physical local hosting passed CommonJS, ESM, Express, npm install and npm ci. The file and editor suite passed. The Android PTY suite found the Git command and both local transport command names and passed its existing terminal checks.
- Monitoring and history passed on the final APK. The monitoring harness needed a longer wait for its two existing npm lifecycle scripts. It observed the npm PID and measured CPU, RSS, health and retained samples. The optional resource restart and manual stop passed.
- A single authorized Quick Tunnel registered one QUIC connection on the final APK. The public HTTPS `/metrics` request reached the disposable origin and matched its PID. Monitoring reported one request, zero errors and unavailable per-tunnel bandwidth. The test stopped the connector.
- The device package-manager regression passed on the v0.8.0 candidate. Its live public npm audit returned a clean result for the disposable fixture. Private npm registry authentication remains unverified.

The final ARM64 debug APK is `build/app/outputs/flutter-apk/app-debug.apk`. The local and installed APKs matched at SHA-256 `ff7aed75239f0e4a611d11de8f78aba31ba9ff25f804ffa5d571041bd2b71c9c`. APK signature, asset CRCs and runtime manifests, npm Sigstore underscore assets, and 16 KiB ELF and ZIP alignment checks passed. Two independent native Git builds reproduced the same signed APK inputs. Execution on a physical 16 KiB device remains untested.

## Verification still open

Live authentication, private cloning and publishing need explicit test credentials and a disposable remote. Long-duration background execution, physical reboot restoration, simultaneous Cloudflare connectors after the last edge DNS failure, live named routing, Cloudflare Access, full shell job control, full VT compatibility and managed npm workspace mutations remain open. Whole-device CPU and per-process network attribution retain the existing unavailable labels. [Prior device evidence](Device_Test_Results_V0.7.0.md)

## Reproduce

```sh
python3 scripts/device_baseline.py .verification/v0.8.0-pre-upgrade.json
scripts/build_git_android.sh
scripts/prepare_git_runtime.sh
flutter analyze --no-pub --no-fatal-infos
flutter test --no-pub
python3 test/host_git.py
(cd android && ./gradlew --offline :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest -Ptarget-platform=android-arm64)
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
apksigner verify --print-certs build/app/outputs/flutter-apk/app-debug.apk
zipalign -c -P 16 4 build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
python3 test/android_git_cancel.py --public
python3 test/android_git_cancel.py --clone-only
bash test/android_git_cli.sh
PYTHONDONTWRITEBYTECODE=1 python3 test/android_git_ui.py
python3 test/host_pty.py --android
python3 scripts/device_baseline.py .verification/v0.8.0-post-regression.json
```
