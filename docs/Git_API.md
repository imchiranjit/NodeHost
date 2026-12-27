# Git and GitHub platform API

Use `nodehost/control/v1`. Except where noted, repository methods require `projectId`. Use repository-relative UTF-8 paths and full object IDs for historical revisions. Kotlin validates every method and applies a fixed argument layout. The channel has no arbitrary command endpoint.

| Methods | Request and result |
| --- | --- |
| `git.runtimeInfo` | Installed runtime, transport and terminal capabilities |
| `git.clone`, `git.empty` | Async preparation. Clone takes `url`, optional `branch`, `depth`, `credentialRef`, `workingDirectory` |
| `git.clone.pending`, `git.clone.inspect`, `git.clone.commit`, `git.clone.discard` | List ready staged imports and resume by `inspectionId`. Commit takes launch configuration |
| `git.status` | `ignored`, `offset`, `limit`, optional `path` or directory restriction. Returns branch, commit, upstream, index and worktree records, and snapshot token |
| `git.init`, `git.identity`, `git.identity.set` | Initial branch, optional author and remote URL. Identity uses repository-local name and email |
| `git.ignore.preview`, `git.ignore.apply` | Current and proposed text, with explicit apply confirmation |
| `git.stage`, `git.unstage`, `git.commit` | Snapshot token, paths or all where applicable, explicit confirmation where required |
| `git.diff`, `git.history`, `git.fileHistory`, `git.commitDetails`, `git.fileRevision` | Bounded patch, git objects and page metadata. Diff modes include staged, unstaged, commit and range |
| `git.branches.*` | List, create, switch, rename, delete merged and set upstream |
| `git.remotes.*` | List, add, update, rename, remove, test, and list remote refs |
| `git.fetch`, `git.pull`, `git.push.preview`, `git.push` | Fetch a remote, fast-forward a configured upstream, or review and push one local branch |
| `git.merge.preview`, `git.merge`, `git.mergeStatus`, `git.mergeContinue`, `git.mergeAbort`, `git.conflict.*` | Preview target, merge, list and inspect conflicts, resolve a path, continue or abort |
| `git.stash.*` | List, diff, create, apply, pop or delete using the selected stash identity |
| `git.credentials.*` | Configure, list masked or remove an explicitly scoped credential, independent of project ID |
| `git.deploy.preview`, `git.deploy.execute` | Review fetched upstream and approve a pinned fast-forward deployment |
| `git.jobs.status`, `git.jobs.list`, `git.jobs.cancel`, `git.operations.history` | Query or cancel active jobs, and read bounded durable operation records |
| `github.account.*`, `github.repositories.*` | Connect, verify, disconnect, browse, search, branches, tags and independently confirmed empty repository creation |

Mutations return a job ID and state. A final job result follows subprocess completion. Cancellation can close the launcher control pipe and stop the process group. Native events include `git.operationStarted`, `git.operationProgress`, `git.operationCompleted`, `git.operationFailed`, `git.repositoryChanged`, `git.statusChanged`, `git.conflictDetected` and `github.accountChanged`. Use the existing stream session and sequence reconciliation and reload active job state after resubscription.

Git failures use stable codes including `GIT_STATUS_STALE`, `GIT_WORKTREE_DIRTY`, `GIT_OPERATION_BUSY`, `GIT_SERVER_RUNNING`, `GIT_AUTH_REQUIRED`, `GIT_TLS_ERROR`, `GIT_NON_FAST_FORWARD`, `GIT_UNSUPPORTED_PROTOCOL` and `DEPLOYMENT_VALIDATION_FAILED`. GitHub separate rate-limit failures use `GITHUB_RATE_LIMITED`.
