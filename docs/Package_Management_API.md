# Package management API

Use `nodehost/control/v1` with a `projectId` UUID. The native layer validates package names, versions, lists, enums, HTTPS routes and consent flags.

| Query | Arguments and result |
|---|---|
| `packages.search` | `query`, optional `offset`, returns `items` and `nextOffset`. Use `packages.search.cancel` for a superseded request. |
| `packages.recent` | Returns recent searches and viewed packages. |
| `packages.metadata`, `packages.versions`, `packages.compatibility` | `name` and optional `version`. Returns publication, local state, available versions and compatibility fields. |
| `packages.listInstalled`, `packages.dependencyTree` | Returns bounded installed rows or flat tree nodes with parent IDs and problems. |
| `packages.listOutdated`, `packages.explain` | Returns installed/wanted/latest comparisons or dependency reasons for `name`. |
| `packages.registry.list`, `packages.registry.test` | Returns effective routes or runs a connectivity probe for an optional scope. |
| `packages.registry.configure`, `packages.registry.remove` | Set `scope` and `url`, or remove a scoped route. Optional `applicationDefault` targets application settings. |
| `packages.registry.setCredential`, `packages.registry.removeCredential`, `packages.registry.revealCredential` | Use `scope`, and `token` for replacement or `confirmed` for reveal. Reveal returns only to the requesting screen. |
| `packages.registry.lifecycle` | `trusted` and explicit `confirmed` when enabling project trust. |
| `packages.cache.info`, `packages.audit.status` | Latest project cache summary and saved audit report. Audit status is NOT_PERFORMED, CLEAR, VULNERABLE, UNAVAILABLE or PRIVATE_UNSUPPORTED. |
| `packages.openLink` | Opens an HTTPS URL through Android after explicit `confirmed`. Uses `url` instead of project context. |
| `packages.history`, `packages.historyDetails` | Recent records, filtered by optional `operation`, or one `jobId` with retained logs. |
| `packages.job.active`, `packages.job.status`, `packages.job.cancel` | Active jobs, snapshot of a `jobId`, and explicit cancellation by `jobId`. |

`packages.install`, `uninstall`, `update`, `installAll`, `cleanInstall`, `dedupe`, `recover`, `audit`, `cache.verify` and `cache.clear` return an accepted job snapshot with a `jobId`. Use the latest snapshot for completion. Install requests use `packages` entries with `name`, optional `version`, `dependencyType` (PRODUCTION, DEVELOPMENT, OPTIONAL, PEER), and `saveStrategy` (DEFAULT, EXACT, CARET, TILDE). Each batch uses one category and save strategy. Uninstall and update accept name-only selections. Package versions accept npm registry tags, exact versions or ranges. The app does not provide a general npm command entry point.

Options include `networkMode` (ONLINE, PREFER_CACHED, OFFLINE), `timeoutSeconds`, `stopRunningServer`, `restartAfterInstall`, `allowLifecycleScripts` and `acceptCompatibilityWarnings`. Audit requires `confirmed` and the effective `auditRegistry` URL. Cache clear requires `confirmed`. Recovery also requires a prior `recoveryId`. Audit fixes use the normal reviewed install/update flow.

Terminal states are COMPLETED, FAILED and CANCELLED. Jobs report QUEUED, WAITING_FOR_SERVER_STOP, VALIDATING, RUNNING, VERIFYING and CANCELLING as applicable. Error codes include `PACKAGE_SPEC_INVALID`, `PACKAGE_OPERATION_BUSY`, `PACKAGE_SERVER_RUNNING`, `PACKAGE_MANIFEST_INVALID`, `PACKAGE_MANIFEST_CONFLICT`, `PACKAGE_ENGINE_MISMATCH`, `PACKAGE_MAJOR_CONFIRMATION_REQUIRED`, `PACKAGE_DEPENDENCY_CONFLICT`, `PACKAGE_CACHE_MISS`, `REGISTRY_CONFIG_INVALID`, `REGISTRY_UNREACHABLE`, `REGISTRY_AUTH_REQUIRED` and `REGISTRY_AUTH_FAILED`.

The existing EventChannel envelope carries `package.jobStarted`, `package.jobProgress`, `package.jobFinished`, `package.jobFailed`, `package.installed`, `package.removed`, `package.updated`, `package.manifestChanged`, `package.dependenciesChanged`, `package.auditCompleted`, `package.cacheChanged` and `package.registryChanged`. Project events contain IDs, affected paths or bounded job state. Use authoritative snapshots after an event sequence gap or Activity recreation. Redacted live log lines arrive through the existing batched log infrastructure.
