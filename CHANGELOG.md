# Changelog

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
