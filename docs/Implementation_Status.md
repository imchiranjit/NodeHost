# Implementation status

## Source implementation vs architecture

| Area | Status |
|---|---|
| Flutter dashboard/config/logs | Implemented; not built or rendered |
| Native ZIP import | Implemented; device and adversarial tests pending |
| Room persistence | Implemented with one JSON-backed configuration entity instead of the proposed normalized tables |
| Server supervisor | Implemented; serialized operations, in-memory live state, limit three total jobs |
| Native group launcher | Host GCC compile and HTTP smoke test passed |
| Native Android Node runtime | Not included; integrator must provide a compatible executable |
| Npm | Integration implemented; runtime/npm assets and real registry test pending |
| Native services | Source implemented; device verification pending; service remains active until OS/user ends it |
| Platform channel | MethodChannel polling rather than EventChannel; long import/export calls complete synchronously from caller perspective, executed off UI thread |
| Start readiness | TCP localhost probe; not ownership verification or HTTP health path |
| Logs | Bounded 64 KiB tail, two 2 MiB rotation files; no cursor/event protocol |
| Export | Source ZIP with exclusions; no full configuration backup |
| Crash recovery | Unexpected exits marked failed; no automatic restart policy |
| Port configuration | Environment variables, no forced rewrite |
| Security | Trusted imports only; plaintext environment in private DB; no separate UID sandbox |
| Boot recovery, wake lock, CPU/RAM telemetry | Not implemented |
| JNI libnode fallback, FFmpeg, Stremio | Not implemented |
| Signed APK/AAB | Not built |

## Verification performed

- Linux host launcher compiled with GCC using -Wall -Wextra -Werror.
- Portable smoke test ran real CommonJS and ESM HTTP server fixtures concurrently; confirmed independent stop and restart and distinct process IDs.
- Bash syntax checks on bootstrap and packaging scripts.
- Archive integrity and XML/source sanity checks performed before delivery.

## Known risks and next tasks

- Test actual execve behavior from nativeLibraryDir and Node shared libraries on Android before relying on this design.
- Verify Android foreground service notification permissions and lifecycle on API 29–35 and real OEM devices.
- A malicious project can escape group supervision by creating a separate session; do not run untrusted projects. Supervisor death and abrupt Android termination need device tests. No guaranteed uptime.
- Port availability check has a race with other apps and the TCP probe can observe another listener.
- ZIP extraction and dependency installation require free storage; archive staging after unexpected process death may need manual cleanup. Extraction has expanded-size and entry-count limits; no disk preflight, job progress or cancellation during ZIP extraction.
- Validate npm's Android paths, certificates, DNS, native module compatibility and cancellation. No shell-based scripts or arbitrary native programs.
- Build, run flutter analyze and Android instrumentation tests after installing toolchain. Add EventChannel, normalized persistence, secret encryption, metrics, boot restoration and lifecycle policy only after runtime feasibility is confirmed.
