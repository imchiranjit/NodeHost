# NodeHost implementation status

## Native media (0.9.0)

NodeHost packages FFmpeg and FFprobe 8.0.3 for Android ARM64 with a separate integrity manifest. Media Tools provides inspection, supervised conversion, audio and text subtitle extraction, thumbnails, VOD HLS and static MPEG-DASH, validation, export and local serving. Android Media3 physically played both formats and switched video representations. Room 10 adds media metadata through a non-destructive migration.

[Architecture](V0.9.0_Architecture.md) · [API](Media_API.md) · [Device acceptance and open checks](Device_Test_Results_V0.9.0.md)

## Source Control (0.8.0)

NodeHost packages native Android Git and a separate Smart HTTPS helper for managed operations and project terminals. Source Control covers local workflows, HTTPS synchronization, GitHub discovery, merge and stash, and an explicitly authorized fast-forward deployment. Room 9 adds Git records through a non-destructive migration. The [device acceptance report](Device_Test_Results_V0.8.0.md) tracks observed results and remaining verification.

[Architecture](V0.8.0_Architecture.md) · [Git workflow](Git_Integration.md) · [Runtime](Git_Runtime.md) · [API](Git_API.md)

## Interactive terminal (0.7.0)

The ARM64 APK packages a native PTY broker and npm executable adapter. The existing supervisor owns terminal sessions and exposes bounded transport and qualified process observations. Flutter renders ANSI output using xterm.dart and reconnects to native sessions. Room stays at schema 8.

[Terminal architecture](V0.7.0_Architecture.md) · [Device acceptance](Device_Test_Results_V0.7.0.md) · [Known restrictions](Terminal_Security.md)

## Resource monitoring (0.6.0)

Monitoring adds generation-scoped process observations, Android device and UID network readings, storage scans, cooperative Node telemetry and bounded history. Resource actions use the supervisor and start disabled. Room schema 8 adds monitoring tables with a non-destructive migration.

See [resource monitoring](Resource_Monitoring.md), [release architecture](V0.6.0_Architecture.md), and [device acceptance and limitations](Device_Test_Results_V0.6.0.md).

## Package manager (0.5.0)

Project details and the file explorer open the package manager. Kotlin owns discovery, supervised npm jobs, file coordination, registry authentication, audit and cache. Room 7 adds bounded operation history and package settings through a non-destructive migration. The ARM64 Node.js, npm, cloudflared and launcher bytes retain the verified baseline.

Graphical mutations use the project root. Workspace mutation, native addon compilation, private-registry production authentication and device-specific acceptance are tracked in the [package manager guide](Package_Manager.md) and [0.5.0 device report](Device_Test_Results_V0.5.0.md). The results below remain historical.


## v0.4.0 file manager and editor

The Flutter file manager and editor use native project-relative operations, Android Documents, atomic revision-checked saves, bounded search, and project-scoped drafts, versions and trash. File changes integrate with dependency status and the existing server supervisor. Room stays at version 6. See the [feature architecture](V0.4.0_Architecture.md) and [observed device results](Device_Test_Results_V0.4.0.md).

## Advanced process and project management

The phase adds generation-scoped supervision, separate install and bulk progress, bounded restart policies, execution history, trusted npm commands, local health probes, encrypted environment profiles, dependency fingerprints, verified runtime assets, rotated logs, foreground-service counts, boot opt-in and Flutter event reconciliation. The [v0.3.0 architecture](V0.3.0_Architecture.md) records API contracts and supported behavior. The [device acceptance report](Device_Test_Results.md) records actual results and blockers.

Live named tunnel routing, Cloudflare Access visitor policy and execution on a physical 16 KiB Android device remain pending. Actual reboot and device policy acceptance require separate verification.

## v0.2.0 baseline results

## Runtime and device

Testing used a Xiaomi 2201116PI running Android 13 (API 33), ARM64, with 4 KiB kernel pages and USB ADB. The debug-signed APK was installed in place over v0.1.0. All three existing projects were visible after the Room 1 to 2 migration.

| Check | Result |
|---|---|
| Connector pin | cloudflared 2026.12.2, Go 1.27.5, NDK 28.2.13676358, API 29 target |
| Android ELF | AArch64 ELF64 PIE, interpreter `/system/bin/linker64`, dependencies `liblog.so`, `libdl.so`, `libc.so` |
| 16 KiB compatibility | Four connector LOAD segments aligned to 16 KiB. The APK passed `zipalign -c -P 16 -v 4`. Physical tests ran on a 4 KiB device. |
| Reproducibility | Independent cross-build output matched the staged connector, APK metadata and extracted device binary byte for byte |
| Android version command | `cloudflared version 2026.12.2 (built 2026-12-17T13:15:26Z)` |
| Edge discovery | Both SRV targets resolved via the upstream authenticated DNS-over-TLS fallback |
| QUIC and HTTP/2 | Both edge groups passed QUIC and HTTP/2 handshake prechecks on port 7844. Forced QUIC and forced HTTP/2 connectors each registered and served the authorized CommonJS fixture. |
| Cloudflare HTTPS | The Android provisioning request succeeded, and the workstation received the expected fixture body from both the forced QUIC and HTTP/2 runs |
| Node preservation | The staged and APK-packaged Node/launcher hashes match the v0.1.0 baseline |
| npm preservation | The prior and new APKs contain the same 2,130 npm files, with matching combined digest |
| Local server regression | Installed app passed separate CommonJS, ESM, and Express requests, `npm install` and `npm ci` |
| Remote Access UI | Rendered the available bundled runtime, local origin, tunnel controls and disabled-by-default state for an existing project |
| Foreground service | The dashboard started the existing Express fixture locally. ADB reported the hosting service in the foreground with notification ID 1147. The fixture returned HTTP 200 and was stopped from the dashboard. |
| Static checks | Host native-launcher smoke test, shell syntax, and APK checks passed. Flutter analysis reported informational deprecations for Material imports and the pre-existing dropdown API. |

### Baseline checksums

| Artifact | SHA-256 |
|---|---|
| Bundled cloudflared with stdin patch | `9e4a7fe94c44ec093123f5552f5dafa4dbe5e56a2ca155bfb91a21c021e21aac` |
| Node.js v26.13.0 | `16daee8071e298829a2a8a131f6e5ce54c88acaa33d35026039f1056934f90b7` |
| Process group launcher | `c9f3fd2b6b772f3f0dc7211e81f01be0cad95f53e153441b0a4ee371e428c856` |
| npm v11.6.2 asset set | `e9bc55c3dcd91a4936fce0879fb5a43e47436b8d39574dc677afca3c4bfd293f` |

The asset digest hashes each sorted zip entry path, a zero byte and the binary SHA-256 of its contents. It covers the npm asset set independently of APK compression or timestamps.

### Android-specific observations

- Android's default Go resolver returned `connection refused` on `[::1]:53` for the connector's optional TXT feature lookup and the virtual DNS resolver initialization. The edge SRV fallback succeeded and the prechecks resolved both target address sets. Blocking outbound TCP 853 can prevent this fallback on affected networks.
- Opening `/proc/self/fd/0` from the installed connector for a named token file returned `permission denied` (exit 255). The bundled source patch adds bounded stdin support for `--token-file -` and leaves normal file handling available.
- The named tunnel workflow requires a real Cloudflare token, a dashboard-created published application route and, if selected, a Cloudflare Access application. Live routing and visitor policy need verification against such an account.

## Installed-app tunnel acceptance

The end-to-end USB ADB suite with `--network-cycle` ended in `INSTRUMENTATION_RESULT: result=PASS`.

- The device instrumentation passed isolated CommonJS, ESM and Express serving and both npm installation paths. It rejected an exposure request without confirmation.
- Independent app-managed Quick Tunnels connected and verified concurrently. Workstation HTTPS responses matched the PID and port of each authorized CommonJS and Express origin, including a repeat with the phone on mobile data and the workstation on Wi-Fi. During that repeat, the Android HTTPS probe for a newly assigned replacement URL timed out. The harness now checks connector readiness separately and verifies the replacement URL from the workstation.
- Turning off Wi-Fi and mobile data moved both connectors to reconnecting and cleared public verification while local PIDs kept serving. Restoring connectivity brought both tunnels back on the same URLs. The phone's network settings were restored.
- Restarting the CommonJS connector assigned a fresh URL without changing the Node PID or disturbing the Express connector. Stopping the CommonJS connector left the Node origin running. Stopping Express stopped its tunnel and cleared its public URL. The final URL snapshots were empty, and the workstation received HTTP 502 or 530 from the closed public routes. ADB showed no surviving connector or launcher processes.
- A rotated synthetic invalid named token reached the connector's token parser through stdin and was rejected. The local origin survived the connector exit, and neither synthetic token appeared in its logs. A valid named route and Cloudflare Access were not exercised.
