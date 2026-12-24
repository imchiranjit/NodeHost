# NodeHost — Android Node.js Server Manager

An Android-first Flutter source project implementing the core of the supplied architecture. Import Node.js ZIPs, inspect package metadata, configure independent ports and launch separate processes with a Kotlin foreground supervisor. No Termux integration.

**Status: development MVP, not a verified APK.** The Android-compatible Node executable and npm distribution are intentionally not present. This environment did not have Flutter, the Android SDK/NDK or an Android device. The portable C launcher and basic HTTP fixtures passed a Linux host smoke test; Android build and runtime feasibility are still gating milestones.

## Implemented source

- Flutter Material 3 adaptive light/dark dashboard, import/configuration screen, live log viewer.
- Native SAF ZIP picker and source export, validated bounded ZIP extraction (Commons Compress), package.json metadata and simple Node script entry detection.
- Room SQLite project configuration, independent port and environment settings.
- Kotlin process registry with three concurrent jobs, port reservation/probe, start, stop, restart, cancel npm installation and stop-all.
- Native C wrapper that launches each project in its own process group and handles graceful termination, group cleanup and parent-death signals on Linux/Android.
- Bundled npm CLI integration (requires supplying npm assets), ci/install with lifecycle scripts disabled.
- Foreground service with persistent notification and stop-all action.
- Stdout and stderr collection, bounded line lengths, log rotation, tail and best-effort redaction.
- CommonJS, ESM and Express ZIP fixtures.
- Export excludes node_modules, .git, .env-prefixed files, symbolic links and UI configuration. Project source can still contain secrets.

## Build environment

Use Linux, Java 17, a supported Flutter SDK with Dart 3.6+, Android SDK Platform 35 and build tools, and an Android NDK with arm64 clang. Initial minSdk 29, ARM64 only. Gradle 8.9, AGP 8.7.3, Kotlin 2.1.0, Room 2.6.1 are proposed pins; validate against your installed Flutter version.

From this directory:

```sh
flutter doctor
./scripts/bootstrap_flutter.sh
```

The bootstrap creates the Gradle wrapper from a temporary Flutter project; it does not overwrite the application source. It installs Flutter dependencies. If needed, set android/local.properties to your SDK and Flutter paths (do not commit this machine-specific file).

## Acquire the Node runtime (required for hosting)

Obtain or build a trusted, supported **Android/Bionic arm64-v8a Node.js executable**, not a desktop Linux ARM64 executable and not the JNI libnode.so from Node.js Mobile. The executable must be PIE, use the Android linker, support Android API 29+, and have suitable ELF alignment for 16 KiB devices. Include all required libraries and their notices; verify dependencies with readelf -d. A Node executable that runs only inside a Termux-specific prefix is not automatically compatible. Do not copy unsigned or unknown binaries from the internet.

The project does not provide an upstream Node cross-compilation recipe or a tested runtime version. Android-specific runtime compilation and packaging are the first development gate in docs/Architecture.md. The following script packages an already-built runtime and compiles the included launcher using the NDK. Supply a matching **npm distribution directory** containing bin/npm-cli.js, lib and node_modules (including npm's own dependencies), plus its license.

```sh
export ANDROID_NDK_HOME=/absolute/path/to/android-ndk
./scripts/prepare_runtime.sh /absolute/path/to/android-node /absolute/path/to/npm
```

This creates android/app/src/main/jniLibs/arm64-v8a/libnode_exec.so and libnh_launch.so, packages npm JS under assets/runtime/npm and records executable checksums. The .so suffix is a packaging convention, not a conversion. Shared-library dependencies must be independently packaged/tested if required. The app resolves executables in applicationInfo.nativeLibraryDir; it does not execute downloaded binaries from writable app storage. The Node executable strategy is a hypothesis pending real-device verification; a fixed service-process JNI fallback is described in the architecture but not implemented.

### Build and install

```sh
flutter analyze
flutter build apk --debug --target-platform android-arm64
adb install -r build/app/outputs/flutter-apk/app-debug.apk
```

Without preparing runtime assets, the app should still allow import/configuration, but server start returns RUNTIME_UNAVAILABLE. For a release APK, configure release signing and run flutter build apk --release --target-platform android-arm64. Validate native artifact alignment and manifest packaging. Do not distribute without runtime security/license review and target SDK/foreground service policy review.

## First device test

1. Import fixtures/basic.zip. Accept the trusted-project warning; choose port 3000 and server.js.
2. Press Start; confirm RUNNING then open http://127.0.0.1:3000 in the phone browser.
3. Import fixtures/esm.zip on port 3001; start it.
4. Stop the first server: port 3000 should close while 3001 remains reachable. Restart 3000.
5. Try importing another server configured for port 3001. It must report PORT_IN_USE and leave the existing process unaffected.
6. Import fixtures/express.zip on port 3002. Install dependencies and inspect npm logs, then start. This requires compatible runtime/npm, a working network and TLS trust.
7. Turn screen off, open app again, stop all from the notification and confirm each port closes.

For LAN access, select all interfaces and use the Android device's network IP from another device. Imported apps must honor HOST/PORT; this setting is not a firewall. A TCP probe is only observed reachability, not proof of listener identity.

## Startup scripts

Supported launch mode is direct Node entry file. Scripts such as "start": "node server.js" supply entry suggestions; arbitrary npm start shell commands, prestart, poststart, nodemon, build scripts and command arguments are not implemented. Install jobs run npm ci when package-lock exists, otherwise npm install, always with --ignore-scripts. Projects requiring native addons or lifecycle scripts may not work. The app deliberately does not silently rewrite ports or execute arbitrary shell commands. Edit source externally and reimport if necessary.

## Project layout

```
lib/main.dart                  Flutter UI
lib/platform.dart              MethodChannel wrapper
android/app/src/main/kotlin/com/nodehost/
  MainActivity.kt              SAF and platform bridge
  HostingService.kt            foreground notification
  Manager.kt                   serialized supervisor and jobs
  Importer.kt                  ZIP inspection and staging
  Store.kt                     Room persistence
native/launcher.c              process group launcher
scripts/                       environment preparation
fixtures/                      test source and ready-to-import ZIPs
test/host_smoke.py              portable integration smoke test
docs/Architecture.md           original requirements
docs/Implementation_Status.md  deviations and validation
```

## Security model

Only import trusted code. All Node processes share the app UID and can access other project files and sensitive data. Separate processes are for lifecycle control, not isolation. Localhost is not authentication. Do not expose arbitrary servers on public networks. Environment variables are stored in the app-private database **in plaintext** in this MVP; do not store valuable credentials. Android backup is disabled, but this is not encryption. Log redaction is best effort and source exports may contain secrets. npm scripts are disabled, but packages still execute when required by the running server.

## Portable verification

```sh
python3 test/host_smoke.py
```

Requires host GCC, Python 3 and Node.js. The test builds the launcher for the host, runs two real Node servers on different ephemeral ports, stops one while the other responds, and starts it again. This is not an Android test.
