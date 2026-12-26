# npm execution engine

The Kotlin executor starts the existing process-group launcher with the APK’s Node executable and the app-owned npm policy adapter. The adapter loads the bundled npm CLI. Node, npm and the launcher are unchanged, including the Android asset rule that retains npm’s underscore-prefixed files.

The supervisor passes an argument vector, a verified project working directory and a fresh environment. A private session provides HOME, TMPDIR, a Node symlink on PATH and scoped npm registry configuration. npm uses the existing per-project `home/npm-cache` location. Parent environment variables, NodeHost project profiles and Android-wide proxy configuration are excluded from package commands. The adapter disallows plaintext HTTP, rejects redirects and rejects requests outside approved registry path prefixes. Git fetches, directory and file specs and remote tarballs outside configured HTTPS routes are blocked.

| npm command | Use |
|---|---|
| `install`, `ci` | Install dependencies, optionally with a validated package list and save flags |
| `uninstall`, `update`, `dedupe` | Mutate selected direct dependencies or deduplicate |
| `ls --all --long --json`, `explain --json` | Read installed module state and explanations in offline mode |
| `outdated --json` | Read installed, wanted and latest versions |
| `audit --json` | Explicit opt-in audit against the approved default registry |
| `cache verify`, `cache clean --force` | Verify or clear the selected project’s cache |

The worker streams bounded lines to the existing redacted project log collector and separately captures bounded structured output. npm can exit 1 for outdated packages or reported vulnerabilities. Those results are interpreted using the response schema. A supported npm ls result can contain missing and invalid dependencies even when the process exits nonzero. Jobs expose indeterminate status rather than invented percentages. Cancellation closes the launcher control pipe. The launcher terminates its process group, including descendants, and releases the reserved PID only after cleanup.

Default operation timeout is 300 seconds, with a supported request range of 5–900 seconds. Read commands have smaller budgets, npm fetches have per-request timeouts, and registry HTTP responses are capped. Large trees and oversized outputs can produce a bounded view or an actionable size error. Explicit offline operations disable lifecycle scripts and block network access at both npm configuration and the adapter. The existing `deps.install` action also uses this executor and selects `npm ci` when it finds a lockfile.
