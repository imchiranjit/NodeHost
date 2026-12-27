# Source Control

Open **Add project** to import a ZIP, clone an HTTPS repository, choose a GitHub repository, or create a minimal local JavaScript project. A clone goes into app-private staging. Choose a branch or tag and an optional depth. Configure the directory containing `package.json`, the Node launch command, port, and network binding. Dependency installation is a separate opt-in. Import leaves the project stopped. The resume action lists completed checkouts awaiting project configuration after the Activity is recreated.

Open **Source Control** on a project to initialize Git, set a repository author, and preview suggested `.gitignore` rules. Ignoring a path does not remove a tracked file from the index or history. Review the working tree and staged diff before committing. Individual changes and selections can be staged or unstaged. Stage eligible excludes recognized sensitive paths and installed npm modules. Explicit stage and push confirmations can include flagged paths after review.

The branch manager distinguishes branches, remote-tracking references and tags. Create a branch at a selected commit, change its upstream or switch to an existing local branch. A dirty switch can be cancelled, preceded by a commit or stash, or sent to Git with its usual protection against overwriting changes. Local deletion uses Git's merged-branch check.

The remote manager supports HTTPS connectivity checks, fetch with optional tags, upstream fast-forward pull, and push after preview. The push count is relative to the local tracking reference. Fetch before relying on that count. A push is subject to remote permissions and branch protection. [Credential security](Git_Credential_Security.md) · [Deployment](Git_Deployment_Workflow.md)

Commit history and diffs are bounded and paginated where applicable. A historical file view reads an object without changing the worktree. Explorer badges and editor branch status come from Git porcelain output. The ordinary file manager protects `.git`. Filenames that include tab or newline characters remain available to Git status and literal index operations. The existing editor and file manager have narrower filename rules.

Stash captures tracked changes. Select **Include untracked files** explicitly when needed. Ignored paths stay in the worktree. A stash can be listed, inspected, applied, popped or deleted. Apply and pop require a clean worktree and can produce conflicts.

## Current boundaries

Managed checkout supports ordinary in-project Git metadata, UTF-8 paths and regular files. Repositories with linked worktrees, external object stores, partial-clone metadata, symlinks in the selected checkout tree or submodule entries are rejected. Managed transport supports HTTPS with platform CAs and direct URLs. SSH, LFS, recursive submodules, rebase, force push, commit signing and desktop Git integrations are outside this release. HTTP/2 is excluded from the native helper build. Diffs have line numbers and changed-file navigation. Wide layouts can show the two sides in separate columns.
