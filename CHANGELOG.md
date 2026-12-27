# Changelog

## 0.9.0

- Added Android ARM64 FFmpeg and FFprobe 8.0.3, an independent runtime manifest, terminal commands, and managed Node.js and npm subprocess resolution.
- Added supervised inspection, conversion, stream copy, audio and subtitle processing, thumbnails and WebVTT sprites.
- Added HLS VOD and static MPEG-DASH with multiple video representations, alternate audio, manifest validation, Android Documents export and loopback-first media serving.
- Added Room 9 → 10 media persistence. The previous project configurations, source hashes, npm extraction and native runtime hashes survived the in-place device upgrade.
- See the [device acceptance report](docs/Device_Test_Results_V0.9.0.md) for playback, measurements and remaining compatibility checks.

## 0.8.0

- Added native Android Git, HTTPS repository import, local source control, history, diffs, branches, remote synchronization, merges and stash.
- Added GitHub token-backed account and repository discovery, scoped HTTPS credentials and an explicitly confirmed fast-forward deployment workflow.
- Integrated Git with the terminal, file explorer, editor, package invalidation, server lifecycle and process monitoring. Added the non-destructive Room 8 → 9 migration.
- See the [device acceptance report](docs/Device_Test_Results_V0.8.0.md) for verified results and open checks.

## 0.7.0

- Added an Android PTY for interactive shell, Node.js REPL, npm, and direct JavaScript sessions.
- Added terminal tabs, keyboard controls, size updates, scrollback, and optional private history and transcripts.
- Integrated project files, editor actions, npm presets, foreground hosting, and generation-scoped metrics.


## 0.6.0

- Added per-process resource monitoring, Android system and UID network readings, storage analysis and connector metrics.
- Added optional Node.js runtime telemetry, CPU and RSS policies, alerts, historical charts and CSV and JSON export through Android Documents.
- Added the Room 7→8 monitoring migration. The launcher now reports its primary child identity before execution when requested. Node.js, npm and cloudflared retain their previous bytes.

## 0.5.0

- Added graphical npm discovery, version and compatibility review, scoped installs, direct dependency removal, within-range updates and lazy dependency inspection.
- Added opt-in auditing, cache verification and cleanup, offline install mode, and HTTPS registry settings with encrypted per-project credentials.
- Unified package mutations with the existing supervisor, launcher, file-editor revision checks, dependency fingerprints, EventChannel and redacted logs.
- Added Room schema 7 for package settings and history through a non-destructive migration. Retained the existing runtime distribution and Android npm asset packaging.

## 0.4.0

- Added project browsing, file operations, Android Documents import and export, sharing, previews and trash.
- Added a Flutter source editor with syntax colors, tabs, revision-aware saves, draft recovery, history, search and replacement, and JSON and JavaScript syntax checks.
- Added dependency invalidation and optional debounced server restarts on save or watched source changes.
- Retained Room schema 6 and the existing ARM64 Node.js, npm, launcher and cloudflared bytes.

## 0.3.0

- Added seven native server states, process generations, configurable graceful shutdown, port ownership and execution history.
- Added restart policies with jitter, a bounded retry episode, a countdown and explicit connector restoration.
- Added contained working directories, separate Node and script arguments, and compatible trusted npm scripts on Android.
- Added local TCP, HTTP and process-only health checks, readiness, and optional policy-driven health recovery.
- Added environment profiles, Keystore encryption, literal .env import, explicit secret reveal and copy, and secret-free profile export.
- Added bulk start, stop and restart, independent concurrency limits, foreground counts, optional wake lock and opt-in boot restoration.
- Added dependency fingerprints, versioned and verified runtime extraction, bounded structured logs and EventChannel reconciliation.
- Preserved the Android ARM64 Node, npm and cloudflared distribution bytes. Updated the launcher for configurable process-group shutdown and PID diagnostics. Added forward-only Room migrations.

## 0.2.0

- Added bundled cloudflared with independent per-project Quick Tunnels and named tunnel configuration.
- Added encrypted connector token storage, token rotation and separate connector readiness and URL verification.

## 0.1.0

- Added Android ARM64 Node.js hosting, ZIP import, concurrent server processes, npm dependency installation and Room-backed project configurations.
