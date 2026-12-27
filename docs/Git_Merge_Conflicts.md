# Resolving merge conflicts

Select a local branch in **Branches and tags → Merge into current branch**. The preview resolves the target commit and reports whether Git can fast-forward. A merge with uncommitted changes is blocked until the worktree is clean.

A non-fast-forward merge pauses before creating a commit. In Source Control, a conflicted file can show its common base, current version, incoming version, and saved worktree text. **Accept current** and **Accept incoming** replace that path and stage the selected side, including deletion where appropriate. To combine changes, use **Edit resolution**, save the file, and choose **Mark resolved**. NodeHost checks for standard conflict markers before staging an edited resolution.

Continue only after reviewing the resulting staged changes and entering a commit message. Abort requires confirmation and can remove changes made for the active merge. Editor drafts remain in private recovery and their revision checks detect changes to the saved files. An unresolved merge blocks managed deployment. A stash apply or pop conflict is resolved in the same file view, with its result staged and committed separately if needed.
