# Database migrations

NodeHost opens the existing `nodehost.db` file through Room. Project UUIDs and source directories retain their original paths. Upserts preserve foreign-key children. No destructive fallback is registered.

| From → to | Changes |
|---|---|
| 1 → 2 | Preserves the original migration that adds per-project tunnel configurations and encrypted connector credentials. |
| 2 → 3 | Adds `server_runs` and `server_intent`, with project foreign keys and a run index. Desired and observed state are independent. |
| 3 → 4 | Adds environment profiles and variables with cascading foreign keys. Creates a default profile, encrypts all legacy environment entries, and removes environment values from project JSON in the migration transaction. |
| 4 → 5 | Adds dependency status, fingerprint, latest job ID and error fields in a separate table. |
| 5 → 6 | Adds optional native launcher PID and process start-tick diagnostics to execution history. |

Launch, health, restart and boot options remain in per-project JSON so existing callers and fields can be preserved without backfilling them. Unset restart and public restoration options remain disabled. Ended records are retained separately from transient process handles. On startup, interrupted runs and install jobs are marked for reconciliation. The supervisor does not adopt processes using stored PIDs.

The encryption migration uses SQLite secure-delete and a subsequent best-effort WAL truncation. Earlier backup media, cloned databases and device-level snapshots can still contain legacy values. Encryption errors abort the migration transaction. For recovery, first unlock the device and retry a corrected APK signed with the same key.

## Backup and rollback

Before upgrading an operational deployment, stop managed workloads cleanly, export project source and any non-secret environment profile data using the app, and retain a securely stored, consistent backup of the existing database, WAL state and private project storage where authorized. Keystore-encrypted records depend on the original device and app key. Record recovery values separately using an approved secret manager.

A database upgraded to schema 6 cannot be opened by the original 0.2.0 binary. Prefer a forward fix signed with the same key. Restore an earlier complete backup only as part of a separately authorized recovery, with its original compatible APK and matching Keystore context. Never clear app data or replace individual database files on a live deployment.

The synthetic Room migration test creates its own schema-2 database, verifies preserved project settings and encrypted tunnel bytes, decrypts the migrated synthetic environment value, and verifies cascading deletion on the isolated test database.

## Schema 6 to 7

Creates package history and package settings tables. Existing project configuration, tunnel, environment, execution and dependency rows are preserved. Package history references projects with cascade deletion and a project/time index. The settings table uses an owner and key pair for per-project and application settings. Registry credentials use ciphertext and IV fields. Project deletion removes package settings for that owner.

## Schema 7 to 8

Creates monitor_points and monitor_alerts. Existing tables and data are preserved. The history and alert clear operations act on their own monitoring tables. Monitoring preferences reside in app-private shared preferences.

## Schema 8 to 9

Creates `git_operations` and `git_credentials`. Operation records use a project foreign key with cascade deletion when a project is associated. Clone preparation can have a null project ID. The coordinator retains 100 operation records per project or staging scope and reconciles interrupted jobs when Source Control opens. Scoped credentials are encrypted using the existing Keystore key. Git objects, refs, index entries, authors and worktrees remain in Git storage. Existing project, package, monitoring, environment and terminal data retain their existing storage.


## Schema 9 to 10

Creates `media_jobs` and `media_inputs`. The job table records operation settings, timestamps, result categories and relative output references. The input table records the filename, size and import time of app-private files. Existing tables and credentials require no data rewrite. A job may retain a historical project ID after the project is removed. On opening Media Tools after process death, queued and running jobs transition to interrupted. Media files stay in app-private storage.
