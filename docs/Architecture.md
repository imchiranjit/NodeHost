# NodeHost — Android Node.js Hosting Platform

See the [native media architecture](V0.9.0_Architecture.md), [source control architecture](V0.8.0_Architecture.md), [interactive terminal architecture](V0.7.0_Architecture.md), [resource monitoring architecture](V0.6.0_Architecture.md), [package manager architecture](V0.5.0_Architecture.md) and [file manager and editor architecture](V0.4.0_Architecture.md) for the current feature boundaries.

**Original engineering specification and historical design targets**

## 1. Purpose and scope

NodeHost is a standalone Android APK that imports Node.js projects from ZIP archives, installs compatible dependencies, configures ports and environment variables, and independently starts, stops and monitors multiple servers. It requires neither root nor Termux. Flutter Material 3 provides the UI; Kotlin owns Android lifecycle and process supervision; an Android-compatible Node runtime executes JavaScript.

The [v0.3.0 architecture](V0.3.0_Architecture.md) describes the current implementation and API, and supersedes the original design targets below. Verification runs are recorded in [Device Test Results](Device_Test_Results.md).

### Requirements

- Import ZIP via Android Storage Access Framework (SAF); detect package.json even inside a single wrapper directory.
- Show package name, version, scripts, engines, dependencies and candidate entry points before installation.
- Configure name, port, host, startup script, working directory and environment variables per project.
- Install dependencies with visible progress and cancellation; support lockfiles and offline prepackaged pure-JS dependencies.
- Run multiple projects concurrently, with independent PID, logs, lifecycle and resource limits where supported.
- Persist configurations across app restarts; reconcile actual process state rather than assuming persisted state is current.
- Provide start, stop, restart, edit, reinstall dependencies, export and delete actions.
- Default to localhost; explicit opt-in for LAN access; no public internet exposure by default.
- Support foreground hosting with notification and stop-all action; optional boot restoration subject to OS restrictions.

### Non-goals for MVP

Arbitrary Linux binaries, universal npm compatibility, Docker, root access, multi-tenant security isolation, guaranteed 24/7 operation, automatic rewriting of arbitrary application ports, public hosting and unrestricted shell execution. Native npm addons, FFmpeg and Stremio are later compatibility work.

## 2. Architecture decisions

| Decision | Choice | Rationale |
|---|---|---|
| UI | Flutter Material 3 | Maintainable cross-platform presentation, Android-first runtime |
| Supervisor | Kotlin foreground service | Survives activity recreation and owns processes |
| Runtime | Android/Bionic Node executable, packaged in APK, subject to proof | Independent child processes and natural CLI semantics |
| Fallback | Node.js Mobile/libnode with fixed service process slots | Embedding alternative if executable approach fails |
| Persistence | Room SQLite, owned by Kotlin | One authoritative store accessible without Flutter UI |
| IPC | MethodChannel + EventChannel; Binder if separate supervisor process | Typed commands and asynchronous events |
| Project storage | App-private files | Avoid shared-storage execution and permission problems |
| Dependencies | Bundled compatible npm CLI, invoked through Node | No external runtime installation |
| Initial ABI | arm64-v8a | Reduce native build complexity; expand after validation |

### 2.1 Runtime strategy and decision gate

Android uses Bionic, not glibc. A desktop Linux ARM64 Node binary is not an Android binary. Build or obtain a maintained Android-compatible runtime using a pinned NDK, supported Node release and reproducible build instructions. Verify ELF architecture, dynamic linker, shared library dependencies, PIE and Android API compatibility. Android 10+ restricts execution from writable app home directories for apps targeting API 29+. Do not solve this by lowering target SDK or assuming chmod is sufficient.

Prototype an executable packaged in the APK native-library directory (for example a PIE executable named libnode_exec.so), with extraction enabled as necessary and path resolved through ApplicationInfo.nativeLibraryDir. A .so suffix does not make an executable valid; test actual execve behavior and packaging on target devices. Bundle required shared libraries and test linker namespace behavior. Do not download executable runtime updates into writable storage. Runtime updates should ship as APK updates. Check current store policies before distribution.

If this fails, use libnode and JNI in separately declared Android service processes (:worker0, :worker1, etc.). Each slot hosts one runtime, receives a project configuration through Binder and exits its own process on shutdown when needed. Declare a finite pool in the manifest; do not assume arbitrary dynamic Android process names. Avoid restarting node::Start in the same process without explicit runtime support. A JNI runtime is not a drop-in replacement for arbitrary npm subprocesses: prototype npm and child_process separately.

### 2.2 Architecture diagram

```mermaid
flowchart TD
  UI[Flutter dashboard and import wizard] --> Bridge[Platform channels]
  Bridge --> S[Native supervisor foreground service]
  S --> DB[(Room database)]
  S --> I[Import and dependency manager]
  I --> FS[(Private project storage)]
  S --> P[Process registry and port allocator]
  P --> A[Node process A]
  P --> B[Node process B]
  P --> C[Node process C]
  A --> L[Log collector]
  B --> L
  C --> L
  L --> FS
  L --> Bridge
  A --> N[Localhost or LAN clients]
  B --> N
  C --> N
```

The Flutter activity never owns process handles. The supervisor is the source of truth for live state. Child processes share the app UID; separate processes provide lifecycle separation, not a security sandbox.

## 3. Repository structure

```text
nodehost/
  lib/
    app/                 # theme, routing, dependency injection
    features/
      dashboard/
      import_project/
      server_details/
      logs/
      settings/
    core/
      models/
      platform/
      validation/
  android/app/src/main/
    kotlin/com/nodehost/
      bridge/            # channel handlers, event serialization
      supervisor/        # service, registry, state machine
      runtime/           # runtime adapter, process launcher
      importer/          # SAF, ZIP validation, package parser
      dependencies/      # npm jobs and compatibility checks
      storage/           # Room entities, DAOs, migrations
      network/           # port probes and health checks
      logs/              # bounded log collector
      boot/              # optional boot receiver
    jniLibs/arm64-v8a/    # pinned native runtime artifacts
    assets/runtime/npm/  # npm JS distribution and licenses
    AndroidManifest.xml
  native/                # NDK build scripts and runtime patches
  test/                  # Flutter unit/widget tests
  integration_test/
  fixtures/              # small sample Node projects
  docs/
```

## 4. Storage and persistence

```text
files/nodehost/
  projects/<uuid>/
    source/              # package.json, JS, node_modules
    logs/                # rotated stdout/stderr
    metadata/            # import manifest, dependency fingerprint
    tmp/
  staging/<job-id>/      # atomic import staging
  runtime/npm/<version>/ # bundled JS assets extracted here
  cache/npm/
```

Use UUIDs for paths, never user-controlled project names. Resolve canonical paths and enforce containment. Keep secrets out of exported ZIPs and logs by default. Use app-private storage, disable or exclude sensitive data from Android backup, and use Android Keystore-backed encryption for stored secrets where appropriate. Secrets passed to Node are necessarily accessible to that project at runtime.

### Database schema

| Table | Fields |
|---|---|
| projects | id UUID PK, name, package_name, version, relative_path, created_at, updated_at |
| launch_configs | project_id FK PK, launch_mode, script_name, entry_path, args_json, port, host, auto_start, restart_policy, health_path |
| environment | project_id FK, key, encrypted_value, is_secret; composite PK |
| dependency_state | project_id FK PK, status, lock_hash, runtime_version, abi, last_install_at, error |
| runs | id UUID PK, project_id FK, pid nullable, generation, started_at, ended_at, exit_code, stop_reason |
| jobs | id UUID PK, project_id nullable, type, state, progress, error_code, created_at |

Enable foreign keys, migrations and transactions. Store desired configuration separately from observed runtime state. Never signal a persisted PID without verifying process identity; PID reuse is possible.

## 5. Import pipeline

```mermaid
sequenceDiagram
  participant U as User
  participant F as Flutter
  participant I as Native importer
  participant D as Database
  U->>F: Select ZIP via SAF
  F->>I: Inspect archive
  I->>I: Validate and stage extraction
  I-->>F: Package metadata and scripts
  U->>F: Confirm port, command and environment
  F->>I: Commit import
  I->>D: Register project transactionally
  I-->>F: Project ID and dependency status
```

1. Obtain URI permission only as needed; copy to staging using streaming I/O.
2. Enforce configurable archive limits (initial proposal: 250 MiB compressed, 1 GiB expanded, 30,000 entries); check available disk space and actual bytes written.
3. Reject absolute paths, traversal, symlinks, special files, duplicate normalized paths and ambiguous case collisions. Validate each entry before writing; do not trust ZIP metadata alone.
4. Locate package.json at root or one wrapper level; if multiple candidates exist, ask user to select. Parse JSON with size and depth limits. Never execute code during inspection.
5. Detect scripts.start, scripts.dev, main and common server.js/index.js candidates. `main` is only a hint, not proof of a server entry point. Support CommonJS and ESM according to package type and extension.
6. Validate configuration, stage metadata, move to final directory on same filesystem and commit DB. Compensate or reconcile orphan directories if DB commit fails.
7. On cancellation or failure, clean staging and retain actionable error. Do not overwrite an existing project implicitly.

## 6. Dependency management

Use a runtime adapter to invoke the bundled npm CLI with an explicit working directory and environment. Example conceptual invocation:

```sh
<node-executable> <npm-cli.js> ci --ignore-scripts --no-audit --no-fund
```

Use `npm ci` with a valid package-lock; otherwise use `npm install`. Default to disabling lifecycle scripts because they execute arbitrary code; provide a clearly explained trusted-project opt-in only if the shell/runtime supports them. A project may require postinstall steps and fail with scripts disabled. Production-only dependencies are optional because some projects require build tools in devDependencies. Never silently drop required dependencies.

Set HOME, TMPDIR, npm_config_cache, PATH and working directory explicitly. npm script execution typically requires a shell and executable resolution; Android /system/bin/sh is not a full desktop Linux environment. Validate npm shebangs, node_modules/.bin behavior, child_process, npm registry TLS, CA certificates and DNS. Do not disable TLS verification. For MVP support direct Node entrypoint launches even if npm script execution is incomplete.

Native addons (.node), node-gyp, prebuilt binaries and platform-specific optional dependencies may fail. Detect and report incompatibility rather than claiming all npm packages work. Reject or reinstall bundled desktop node_modules; optionally accept verified pure-JS dependencies. Cache fingerprint includes lockfile hash, Node version, ABI and install options. Serialize install and run operations for a project; avoid mutating dependencies while running. Bound concurrent install jobs and disk usage.

## 7. Launch configuration and port semantics

```json
{
  "schemaVersion": 1,
  "name": "Catalogue API",
  "launchMode": "nodeEntry",
  "entryPath": "server.js",
  "args": [],
  "port": 3000,
  "host": "127.0.0.1",
  "environment": {"NODE_ENV": "production"},
  "autoStart": false,
  "restartPolicy": "never",
  "healthPath": "/health"
}
```

Inject PORT and HOST after validating user variables. A compatible server must honor them:

```js
const http = require('node:http');
const port = Number(process.env.PORT || 3000);
const host = process.env.HOST || '127.0.0.1';
http.createServer((req,res) => {
  res.setHeader('Content-Type','application/json');
  res.end(JSON.stringify({ok:true}));
}).listen(port,host);
```

A hardcoded port or host is not overridden by environment variables. Display this limitation in the import wizard. Optionally offer source editing or explicit arguments; never silently rewrite arbitrary JS. Host binding is advisory for imported code, not an enforced firewall. Validate port range 1024–65535 for MVP. Reserve ports in supervisor registry under a mutex, probe availability, then launch. The probe has a time-of-check/time-of-use race; handle EADDRINUSE and release reservations on failure. Detect conflicts across wildcard and loopback bindings conservatively. Do not label a port as listening until verified; a TCP probe alone does not prove the listener belongs to the expected project.

## 8. Supervisor and lifecycle

```mermaid
stateDiagram-v2
  [*] --> Stopped
  Stopped --> Starting: start
  Starting --> Running: readiness confirmed
  Starting --> Failed: exit or timeout
  Running --> Stopping: stop
  Running --> Failed: unexpected exit
  Stopping --> Stopped: process exited
  Failed --> Starting: retry
  Failed --> Stopped: reset
```

Dependency jobs have separate states: pending, installing, ready, failed, cancelled. A project cannot start during import, install or deletion. Serialize per-project operations using a mutex or actor; use generation IDs to discard stale callbacks. Global registry enforces port and concurrency limits. Initial default: three concurrent servers, configurable after resource tests.

### Start algorithm

Validate project and runtime compatibility; check dependency status; acquire per-project lock; allocate generation and reserve port; construct argument vector without shell interpolation; create process with explicit cwd and environment; drain stdout and stderr concurrently; register process handle; publish STARTING; poll process and configured readiness endpoint with bounded timeout; publish RUNNING only when readiness criteria met. For non-HTTP projects allow explicit process-only readiness mode and label it accordingly. On failure, terminate owned process tree, release reservation and record error.

### Stop and restart

Send graceful termination to the owned process, wait up to configurable timeout (initial 5 seconds), then force termination if necessary. Ensure descendants are handled: Process.destroy alone may leave grandchildren; prototype native process groups and safe group signaling or limit unsupported subprocess behavior. Drain logs and record exit status. Stop must be idempotent and cancel pending restart. Restart waits for termination and port release before launching a new generation. Never kill unrelated processes by port number.

### Crash recovery

Optional on-failure policy: exponential backoff 1, 2, 4, 8, 16 seconds capped at 60 seconds; stop after five failures within ten minutes. Reset after sustained healthy operation. Persist desired state but not assumptions about live processes. On supervisor restart reconcile owned children using verified identity or mark interrupted; do not blindly adopt PIDs. Define and test orphan cleanup strategy for supervisor death. Default restart policy is never.

## 9. Android integration

Declare INTERNET, FOREGROUND_SERVICE and applicable foreground service type permission, optional WAKE_LOCK, POST_NOTIFICATIONS and RECEIVE_BOOT_COMPLETED. Select a legally appropriate foreground service type based on actual behavior and target SDK; generic long-running hosting may require specialUse with declared subtype and distribution review. Do not mislabel as media playback or data sync to evade restrictions. Start from visible user action, promptly call startForeground, and expose a persistent notification with server count and stop-all action. Android background-start restrictions, foreground service time limits for some types, OEM battery management and user force-stop prevent guaranteed uptime. Boot restoration is best effort and subject to target SDK restrictions; if prohibited, show a user-action notification instead where allowed.

Use a partial wake lock only while explicitly requested and servers are active; release on all shutdown paths. Screen-off hosting increases battery and thermal load. Activity recreation must not stop servers. A user force-stop must be respected. No hidden persistence or automatic restart after force-stop.

## 10. Flutter/native API contract

Channels: `nodehost/control/v1` and `nodehost/events/v1`. JSON-compatible maps; every command includes requestId. Long operations return job IDs immediately. Native layer validates every argument independently of UI.

| Method | Arguments | Result |
|---|---|---|
| runtime.info | none | version, ABI, capabilities |
| project.inspect | uri | jobId |
| project.commit | inspectionId, config | jobId |
| project.list | none | project snapshots |
| project.update | id, config, revision | updated snapshot |
| project.delete | id | jobId |
| deps.install | id, options | jobId |
| server.start | id | accepted, generation |
| server.stop | id | accepted |
| server.restart | id | accepted |
| server.stopAll | none | accepted |
| server.snapshot | id optional | live snapshot(s) |
| logs.read | id, cursor, limit | entries, nextCursor |
| job.cancel | jobId | accepted |
| project.export | id, destinationUri, options | jobId |

Event envelope:

```json
{"version":1,"type":"server.state","sequence":42,"projectId":"uuid","generation":3,"timestamp":"2026-12-24T12:00:00Z","payload":{"state":"RUNNING","pid":12345,"port":3000}}
```

Event types: server.state, server.exit, server.metrics, log.batch, job.progress, job.finished, runtime.warning. Reconnect by fetching snapshots and log cursors; sequence gaps trigger resync. Do not stream unlimited logs through EventChannel. Errors use stable codes such as ZIP_INVALID, ZIP_LIMIT, PACKAGE_NOT_FOUND, RUNTIME_UNAVAILABLE, ABI_UNSUPPORTED, DEP_INSTALL_FAILED, PORT_IN_USE, START_TIMEOUT, PROCESS_EXITED, STORAGE_FULL, PERMISSION_DENIED and INVALID_STATE. Include safe user message, diagnostic details and retryability.

## 11. UI and UX

Dashboard: counts of running/stopped/failed servers; cards with name, status, configured and observed port, uptime, start/stop/restart and logs. Import wizard: select ZIP, inspect package, choose startup mode, configure port and host, environment variables, dependency options, review trust warning, install progress. Details: configuration, dependency status, runtime compatibility, health, logs, export and delete. Logs: stdout/stderr filters, search, pause autoscroll, copy selected text, export redacted logs. Settings: runtime version, concurrency, log retention, battery policy, cache size, optional boot restoration.

Use Material 3, light/dark themes, accessible contrast, screen-reader labels and responsive layout. Disable conflicting operations during jobs; show explicit errors and retry actions. Confirmation required for deletion, LAN exposure, lifecycle script execution and stop-all. Show configured URL with copy/open action, never imply external access without verification. Provide sample project to validate runtime immediately after installation.

## 12. Logging and monitoring

Drain stdout/stderr on independent background tasks to prevent pipe deadlocks. Decode UTF-8 incrementally, handle partial lines and bound individual line size. Timestamp at receipt; preserve stream identity and generation. Rotate logs (proposal: 5 files × 2 MiB per project), bound in-memory queue and batch UI updates. Indicate dropped lines when backpressure occurs. Redact known secret values where feasible; redaction is not a guarantee. Never log complete environment maps.

Use monotonic time for uptime. Read available own-process metrics or use cooperative Node telemetry; Android restricts some /proc access. Report unavailable metrics as unknown, not zero. CPU sampling requires deltas and elapsed time; document whether normalized per core or total. RAM RSS differs from PSS; label metric. Monitor storage, process count and thermal conditions; warn rather than invent hard memory isolation. Optional Node heap limits do not bound native memory.

## 13. Security and threat model

Imported ZIPs and npm packages are executable code. Only run trusted projects. All normal child processes share app UID, so a malicious project may access other project files, secrets, network and app-private data. Separate processes are not tenant isolation. Do not advertise this as a sandbox. Strong isolation requires separate UID or a separately engineered sandbox with constrained IPC and filesystem access; Android isolated services have significant storage/network constraints and are outside MVP.

Threats and controls: ZIP traversal and decompression bombs → bounded validated extraction; command injection → argument arrays, no concatenated shell commands; dependency supply chain → lockfiles, scripts disabled by default, explicit trust; LAN exposure → loopback default and warning; secret leakage → encrypted storage, redaction, backup exclusions; denial of service → concurrency, log and storage limits; runtime tampering → pinned artifacts, checksums, signed APK updates; unsafe deletion → canonical containment and stop-before-delete. Do not expose supervisor control API over HTTP. Localhost is not authentication: other Android apps may connect to listening ports. Imported projects must implement their own authentication when needed. LAN mode should be limited to trusted networks. No automatic router port forwarding.

## 14. Stremio and media compatibility

Treat Stremio server as a test fixture only when obtained from an authorized distribution. Identify exact server version, Node requirements, native addons, external binaries, writable paths, cache configuration, network bindings and license obligations. Verify basic HTTP endpoints before testing legal sample media. FFmpeg must be built for Android ABI and packaged in an executable-compatible location; verify codecs, subprocess launch, licensing and thermal impact. Test HLS, seeking, subtitles, concurrent clients and cleanup. Do not claim compatibility until measured. A Stremio addon HTTP service is distinct from the full streaming server and may be much easier to support.

## 15. Build and release

Pin Flutter, Gradle, Kotlin, JDK, NDK, Node and npm versions after prototype validation. Keep native build scripts and checksums in repository; record source commits, patches and licenses. Build arm64 first; test release APK, not just debug. Verify native packaging and alignment including 16 KiB page-size compatibility on relevant Android devices. Add ABI splits later. CI stages: lint, unit tests, native build, artifact verification, Flutter build, emulator smoke test, physical-device acceptance, signed release. Keep signing keys outside repository. Produce APK for sideloading and AAB only after distribution policy review. Document third-party notices and FFmpeg license configuration. Runtime upgrades require regression tests and dependency fingerprint invalidation.

## 16. Testing and acceptance criteria

| Test | Expected result |
|---|---|
| Fresh APK on non-root ARM64 phone | Sample HTTP server responds without Termux |
| Two or three independent servers | Distinct ports respond simultaneously |
| Stop one server | Its port closes; other servers remain responsive |
| Restart repeatedly | No leaked processes, ports or unbounded logs |
| Duplicate port | Clear error, existing server unaffected |
| ZIP traversal/bomb | Rejected; no writes outside staging |
| Wrapped ZIP and ESM project | Correct detection and launch |
| Missing/invalid package.json | Actionable import error |
| npm lockfile install | Compatible fixture installs with logs |
| Unsupported native addon | Explicit compatibility error |
| Hardcoded port | Mismatch reported; no false readiness |
| Activity recreation | Running servers survive |
| Screen off and battery restrictions | Behavior measured and documented |
| Force stop/reboot | No false running state; permitted restoration only |
| Crash loop | Bounded retry and visible failure |
| Large logs | Rotation and responsive UI |
| LAN opt-in | Reachable on trusted Wi-Fi; localhost default verified |
| Low storage/cancel | No partial registered project or corrupt install |

Use unit tests for parsers, path validation, state machine, port registry, command construction and database migrations; instrumentation tests for SAF, services, process lifecycle and permissions; Flutter widget tests for state and errors. Physical-device matrix should cover Android 10 through current supported releases, at least one aggressive OEM battery manager, ARM64 and later emulator ABI. Test process death, network changes, screen lock, thermal stress and APK upgrades. Record exact device, OS, runtime build and observed results.

## 17. Implementation milestones

1. Runtime feasibility: package native runtime, run HTTP fixture, verify release APK on real phone. Gate: no external runtime and reproducible build.
2. Process supervisor: launch three fixtures, independent stop/restart, stdout/stderr, port conflicts, cleanup. Gate: no orphan processes in repeated tests.
3. Import and persistence: SAF, secure extraction, package inspection, Room, transactional recovery.
4. npm: bundled CLI, lockfile install, cache, cancellation, compatibility diagnostics. Gate: Express and WebSocket fixtures work; document unsupported scripts/addons.
5. Flutter UI: dashboard, wizard, details, logs, settings and channel contracts.
6. Android lifecycle: foreground service, notification, battery behavior, optional boot restoration.
7. Hardening: security tests, resource limits, release packaging and licenses.
8. Optional media: FFmpeg and Stremio compatibility investigation.

## 18. Open decisions and limitations

- Exact Node version, NDK version, minimum SDK and target SDK must be selected after runtime proof; proposed initial minimum Android 10/API 29.
- Native executable packaging is a hypothesis requiring real-device verification; fallback libnode has different npm and process limitations.
- No universal port override, universal npm support, strong project isolation or guaranteed background uptime.
- Store distribution and foreground service classification require current policy review.
- The original specification preceded the APK prototype. See the current implementation and device results linked above.

## 19. Engineering references

- Node.js Mobile: https://github.com/nodejs-mobile/nodejs-mobile
- Node.js documentation: https://nodejs.org/docs/latest/api/
- npm CLI documentation: https://docs.npmjs.com/cli/
- Android foreground services: https://developer.android.com/develop/background-work/services/fgs
- Android 10 behavior changes: https://developer.android.com/about/versions/10/behavior-changes-10
- Android NDK: https://developer.android.com/ndk
- Android page sizes: https://developer.android.com/guide/practices/page-sizes
- Android SAF: https://developer.android.com/training/data-storage/shared/documents-files
- Flutter platform channels: https://docs.flutter.dev/platform-integration/platform-channels
- Room: https://developer.android.com/training/data-storage/room

These are reference starting points, not a claim that current versions or policies were independently verified for this document.


## 16. Cloudflare Tunnel in v0.2.0

### Connector build and DNS

The APK extracts a pinned Android ARM64 PIE as `libcloudflared_exec.so` in `ApplicationInfo.nativeLibraryDir`. The source pin is cloudflared 2026.12.2 at `73fc76dfd2d2af8e9714d0b31fbb81b95e4f40df`, with Go 1.27.5 and NDK 28.2.13676358 targeting Android API 29. The build uses `GOOS=android`, CGO with Bionic, a fixed source timestamp, and external linking with 16 KiB alignment. The verifier checks the executable's PIE marker, dynamic linker, load segments, system dependencies and the hash recorded in APK metadata. The package-manager marker and `--no-autoupdate` disable self-updates. Replace the executable by upgrading the APK. [Pinned connector source](https://github.com/cloudflare/cloudflared/tree/73fc76dfd2d2af8e9714d0b31fbb81b95e4f40df)

CGO enables Android's system address resolution for host targets. General Go SRV and TXT handling can still try `[::1]:53`. The pinned connector's edge discovery falls back to authenticated Cloudflare DNS-over-TLS on TCP 853 and resolves the returned edge hostnames through the normal address lookup. This follows the upstream resolver logic without changing the device DNS settings. The connector's `dns-resolver-addrs` flag belongs to the virtual DNS service. The observed optional TXT and virtual resolver errors are covered in [Implementation Status](Implementation_Status.md). [Upstream discovery source](https://github.com/cloudflare/cloudflared/blob/73fc76dfd2d2af8e9714d0b31fbb81b95e4f40df/edgediscovery/allregions/discovery.go)

### Lifecycle and state

The Kotlin server supervisor serializes connector state changes on its existing executor. Each active project has an independent launcher process, a connector child process group, a monotonic generation ID, and capped log files. A loopback port probe and a live Node process are required to launch. Startup is limited to 55 seconds. After readiness is lost, the connector can retry within a 75-second reconnect window. The native launcher handles group termination and parent death. Server stop, restart and foreground stop-all wait for the associated connector to exit before stopping the Node process. A connector exit changes only tunnel state.

A Quick Tunnel's validated HTTPS address comes from the pinned connector's structured startup log. Its loopback readiness endpoint verifies the connector ID and active edge connection count. Separate asynchronous HTTPS HEAD requests verify a successful Cloudflare response without following redirects. A successful response is a reachability observation, and the two-fixture device test verifies origin identity by matching each response's port and PID. Quick URLs live in session state and are cleared at stop/restart. There is no automatic exposure after launch or upgrade. Runtime state is observed through MethodChannel polling, and uptime uses monotonic time.

### Storage and authorization

Room migrates the existing projects database in place from schema 1 to 2 and adds a tunnel row keyed by project ID. The row contains user configuration and, for named tunnels, encrypted credentials. Quick URLs and live readiness never enter Room. Named tunnel tokens use Android Keystore AES-GCM and per-project associated data. The decrypted token is passed through a pipe using the connector's `--token-file -`. The bundled source patch reads stdin directly because Android denied reopening `/proc/self/fd/0`. Tunnel logs live outside source exports. Named logs keep allowlisted connector messages and redact warnings and errors to a generic description. A named hostname and route are configured in the Cloudflare dashboard, and the front end can recognize a hostname configured for Cloudflare Access. Cloudflare runs the visitor policy independently of the connector credential. [Cloudflare run parameters](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/configure-tunnels/run-parameters/)

### Platform channel

The existing `nodehost/control/v1` channel exposes `tunnel.runtimeInfo`, `tunnel.configure`, `tunnel.start`, `tunnel.stop`, `tunnel.restart`, `tunnel.stopAll`, `tunnel.snapshot`, `tunnel.list`, `tunnel.logs.read` and `tunnel.remove`. Start and restart require `confirmed: true`. Configure accepts `enabled`, `mode` (`quick` or `named`), `hostname`, `accessProtected` and a write-only `token`. The snapshot carries independent connector and public verification flags, the loopback origin, assigned or configured HTTPS URL, generation, uptime, and failure message. Opening and sharing use the active snapshot through Android intents.
