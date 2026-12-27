# NodeHost — Android Node.js Server Manager

NodeHost v0.9.0 runs trusted Node.js projects on ARM64 Android and includes native media tools. The APK bundles Node.js, npm, a native process-group supervisor, FFmpeg and FFprobe. Cloudflare Tunnel hosting remains optional.

- Browse project files, import and export with Android Documents, edit source in multiple tabs, and recover drafts, versions, and deleted files.
- Search and filter projects, select multiple projects, and follow the outcome of each bulk start, stop or restart.
- Launch a CommonJS or ESM entry file with separate Node flags and script arguments, or opt in to a compatible package.json script.
- Configure local readiness and health probes, restart limits, timeouts, and boot restoration per project.
- Manage environment profiles with encrypted secrets. Inspect execution history and search bounded, redacted logs.
- Discover registry packages, inspect versions and installed dependency trees, review updates, and run supervised package changes. The package manager also handles project registries, audits, cache verification and offline installs.
- Open Monitoring for active process usage, device and UID network readings, storage analysis, charts, policies, alerts and Android Documents export. [Monitoring guide](docs/Resource_Monitoring.md)
- Use Settings to verify APK runtime assets or rebuild the extracted npm bundle.

Open **Source Control** from a project to manage a local Git repository, review changes, synchronize an HTTPS remote, or preview a fast-forward deployment. **Add project** offers Git and GitHub imports alongside ZIP import. Native Git is also available in project terminals. [Git guide](docs/Git_Integration.md) · [GitHub authentication](docs/GitHub_Authentication.md) · [v0.8.0 verification](docs/Device_Test_Results_V0.8.0.md)

See the [v0.7.0 device results](docs/Device_Test_Results_V0.7.0.md), [v0.6.0 architecture](docs/V0.6.0_Architecture.md), [v0.6.0 device results](docs/Device_Test_Results_V0.6.0.md), and [implementation status](docs/Implementation_Status.md). Earlier releases cover the [package manager](docs/Package_Manager.md), [file manager](docs/File_Manager.md), and [code editor](docs/Code_Editor.md).

## Media Tools

Inspect media, convert or remux files, extract audio and subtitles, generate thumbnails and sprites, and package HLS VOD or MPEG-DASH. Serve completed outputs on the device or explicitly enable LAN access. Managed Node.js projects inherit `FFMPEG_PATH` and `FFPROBE_PATH`. [Media Tools](docs/Media_Tools.md) · [Android FFmpeg build](docs/FFmpeg_Android_Build.md) · [Device acceptance](docs/Device_Test_Results_V0.9.0.md)

## Interactive terminal

Open **Terminal** from the dashboard, file manager, editor, or package manager. NodeHost provides an Android PTY, project and general shells, the bundled Node.js REPL, explicit npm commands, and independently managed tabs. Terminal commands have access to files available to NodeHost's Android UID. History and transcript persistence require opt-in.

[Terminal guide](docs/Interactive_Terminal.md) · [Terminal security](docs/Terminal_Security.md) · [Terminal architecture](docs/V0.7.0_Architecture.md)

## Build environment

Use Linux, a full JDK, Flutter, Android SDK Platform 35 with build tools, and an Android NDK with ARM64 clang. The v0.4.0 build used Flutter 3.50.4, Dart 3.14.4 and the Android Studio JDK. Java and Kotlin bytecode target Java 17. Initial minSdk 29, ARM64 only. Use the Gradle wrapper and the AGP, Kotlin and Room versions pinned in the Android build files. Gradle builds the terminal executables with NDK 28.2.13676358 installed under the Android SDK.

From this directory:

```sh
flutter doctor
./scripts/bootstrap_flutter.sh
```

The bootstrap creates the Gradle wrapper from a temporary Flutter project; it does not overwrite the application source. It installs Flutter dependencies. If needed, set android/local.properties to your SDK and Flutter paths (do not commit this machine-specific file).

## Acquire the Node runtime (required for hosting)

Obtain or build a trusted, supported **Android/Bionic arm64-v8a Node.js executable**, not a desktop Linux ARM64 executable and not the JNI libnode.so from Node.js Mobile. The executable must be PIE, use the Android linker, support Android API 29+, and have suitable ELF alignment for 16 KiB devices. Include all required libraries and their notices; verify dependencies with readelf -d. A Node executable that runs only inside a Termux-specific prefix is not automatically compatible. Do not copy unsigned or unknown binaries from the internet.

The current baseline uses Node.js v26.13.0. The following script packages an already-built runtime and compiles the included launcher using the NDK. Supply a matching **npm distribution directory** containing bin/npm-cli.js, lib and node_modules (including npm's own dependencies), plus its license.

```sh
export ANDROID_NDK_HOME=/absolute/path/to/android-ndk
./scripts/prepare_runtime.sh /absolute/path/to/android-node /absolute/path/to/npm
```

This creates android/app/src/main/jniLibs/arm64-v8a/libnode_exec.so and libnh_launch.so, packages npm JS under assets/runtime/npm and records executable checksums. The .so suffix is a packaging convention, not a conversion. Shared-library dependencies must be independently packaged/tested if required. The app resolves executables in applicationInfo.nativeLibraryDir; it does not execute downloaded binaries from writable app storage.

## Bundle cloudflared

Use NDK **28.2.13676358** on Linux x86-64. The script fetches the official release source, checks the pinned Git commit, verifies the Go download SHA-256 and cross-compiles with Bionic and the API 29 NDK compiler. It stages the connector executable, upstream license and build metadata. Keep the staged Node and npm artifacts in place. [Cloudflared release 2026.12.2](https://github.com/cloudflare/cloudflared/releases/tag/2026.12.2)

```sh
export ANDROID_NDK_HOME=/path/to/ndk/28.2.13676358
./scripts/prepare_cloudflared.sh
```

## Bundle Git

Build and stage the ARM64 Git runtime using the same Android NDK before building an APK with Source Control.

```sh
scripts/build_git_android.sh
scripts/prepare_git_runtime.sh
```

See the [Git runtime build and distribution guide](docs/Git_Runtime.md) for pinned sources, checksums, certificate trust and license obligations.

## Build and install

```sh
flutter analyze --no-fatal-infos
flutter build apk --debug --target-platform android-arm64
python3 scripts/verify_runtime_apk.py build/app/outputs/flutter-apk/app-debug.apk
./scripts/verify_cloudflared.sh build/app/outputs/flutter-apk/app-debug.apk
adb install -r build/app/outputs/flutter-apk/app-debug.apk
```

Without preparing runtime assets, the app should still allow import/configuration, but server start returns RUNTIME_UNAVAILABLE. For a release APK, configure release signing and run flutter build apk --release --target-platform android-arm64. Validate native artifact alignment and manifest packaging. Do not distribute without runtime security/license review and target SDK/foreground service policy review.

## Remote Access

Start the local server, open its **Remote Access** screen from the dashboard, enable Quick Tunnel, then confirm **Start tunnel**. The screen distinguishes URL assignment, connector readiness and an observed HTTPS response. A tunnel restart gets a new temporary address. Stopping the tunnel leaves the local server running. Stopping the local server stops its tunnel first. [Cloudflare Quick Tunnels](https://developers.cloudflare.com/tunnel/get-started/quick-tunnels/)

For a named tunnel, create a remotely managed tunnel and published application route in the Cloudflare dashboard. Use the exact local origin shown on the project's Remote Access screen as the route's service URL. Enter the public hostname and connector token in **Named tunnel settings**, enable the named tunnel, and confirm the start. To rotate the token, stop the connector, rotate the token in Cloudflare, save the replacement in NodeHost, then start again. Configure visitor policy in Cloudflare Access and select the Access option in NodeHost to skip its anonymous verification request. The connector token authenticates the connector to Cloudflare. Visitor authorization comes from the application or its Access policy. [Cloudflare tunnel permissions and rotation](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/configure-tunnels/remote-tunnel-permissions/)

The phone needs outbound access to the provisioning API and the edge. If Android's Go SRV lookup tries the loopback DNS port, the upstream connector uses TLS-verified DNS-over-TLS on TCP 853. Networks that block that fallback can prevent setup. The in-app HTTPS probe uses a credential-free HEAD request with redirects disabled. Endpoints that require login, redirect, or reject HEAD may work in a browser while the screen still shows verification pending.

## First device test

1. Import fixtures/basic.zip. Accept the trusted-project warning; choose port 3000 and server.js.
2. Press Start; confirm RUNNING then open http://127.0.0.1:3000 in the phone browser.
3. Import fixtures/esm.zip on port 3001; start it.
4. Stop the first server: port 3000 should close while 3001 remains reachable. Restart 3000.
5. Try importing another server configured for port 3001. It must report PORT_IN_USE and leave the existing process unaffected.
6. Import fixtures/express.zip on port 3002. Install dependencies and inspect npm logs, then start. This requires compatible runtime/npm, a working network and TLS trust.
7. Turn screen off, open app again, stop all from the notification and confirm each port closes.

For LAN access, select all interfaces and use the Android device's network IP from another device. Imported apps must honor HOST/PORT; this setting is not a firewall. A TCP probe is only observed reachability, not proof of listener identity.

## Launch commands and dependencies

**Node entry file** passes Node flags before the contained script path and passes each script argument as a separate value. Use `--option=value` for flags with values. NodeHost injects `PORT` and `HOST`. The application must bind to those settings.

**npm script** runs the selected package.json script from the configured working directory using Android’s `/system/bin/sh`. Trust must be confirmed per project. Use a simple `node` command, such as `node server.js` or `node --max-old-space-size=256 server.js`. Node resolves to the APK executable through a symlink on the command path. Invoking that executable through `process.execPath` can also work. npm pre- and post-scripts, desktop command chains, package binary shebangs targeting `/usr/bin/env`, node-gyp and non-Android native addons are outside this supported launch mode. Select a Node entry or adjust the project on a development machine when a script is incompatible.

Dependency installation uses `npm ci` with a lockfile and `npm install` otherwise, including development dependencies and keeping lifecycle scripts disabled. The fingerprint includes the manifests, effective registry routes, bundled runtime identity and Android ABI. The status distinguishes stale, installing, ready, failed and cancelled operations.

## Security and remote access

Only import trusted code. Projects share the Android app UID and can access other projects’ private files. Environment profiles store secrets with Android Keystore-backed AES-GCM. Use the explicit Reveal or Copy secret controls in Environment. Profile exports omit secrets. Source ZIPs exclude environment profiles and omit plaintext `.env`, `.env.*` and `.npmrc` files by default. Android backup and transfer rules exclude app data. Project source can still contain embedded credentials. Keep secrets out of command arguments and application output.

Server and health configuration default to loopback. Localhost is reachable by other apps on the device. Use application authentication where needed. Tunnel setup, crash recovery with a connector, and boot restoration with a connector each require their relevant opt-in. See [environment security](docs/Environment_Security.md) and [background execution](docs/Android_Background_Execution.md).

## Project layout

- `lib/features/` contains the dashboard, launch and recovery settings, environment, details, logs, file manager, source editor, package manager and app settings.
- `android/app/src/main/kotlin/com/nodehost/` contains the Flutter bridge, supervisor, process registry, native runtime and dependency adapters, Room repositories, and tunnel integration.
- `native/` and `scripts/` contain the launcher and reproducible runtime build and verification scripts.
- `fixtures/`, `test/` and `android/app/src/androidTest/` contain portable and physical-device regression coverage.

## Portable verification

```sh
flutter analyze --no-fatal-infos
flutter test
python3 test/host_smoke.py
python3 test/host_launcher.py
```

Requires host GCC, Python 3 and Node.js. The test builds the launcher for the host, runs two real Node servers on different ephemeral ports, stops one while the other responds, and starts it again. This is not an Android test.


## Physical-device tunnel test

The separate instrumentation APK imports the checked-in fixture ZIPs. A workstation with curl and USB ADB validates the public responses and observes closure. Run this with explicit authorization to publish the two sample servers. Add `--network-cycle` over USB ADB to temporarily disable and restore Wi-Fi and mobile data.

```sh
(cd android && ./gradlew :app:assembleDebugAndroidTest)
adb install -r build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e suite advanced com.nodehost.test/com.nodehost.TunnelSmoke
python3 test/android_tunnel_smoke.py --authorize-fixtures
python3 test/android_background_smoke.py
```
