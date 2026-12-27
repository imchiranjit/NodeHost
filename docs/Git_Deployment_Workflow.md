# Update and deploy

From **Source Control → Remotes**, fetch the configured upstream first. The guided deployment preview shows branch divergence and up to 50 incoming commits from the last fetch. It records the selected revision and verifies it again when the operation starts. A fast-forward update requires a clean worktree and a configured upstream.

Authorize stopping the selected server and associated connector if they are active. The deployment advances through the Git update and launch validation. Optional dependency installation uses the existing supervised npm path with lifecycle scripts disabled. Starting and verifying the server and restoring the configured connector each require an explicit selection. Automatic build scripts are unavailable.

The Git operation record shows completed stages, prior and resulting revisions, and the package job reference where applicable. Review package history and project logs for npm or runtime errors. A failure can leave a fast-forward update applied with the server stopped. Use Source Control, package status, and launch validation to decide how to recover. Deployment is a sequence of supervised steps. Git revision changes do not roll back runtime state, installed dependencies or data files.
