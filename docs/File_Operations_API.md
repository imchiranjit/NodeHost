# File operations API

File and editor methods extend `nodehost/control/v1`. Requests identify a project with `projectId` and a path with `relativePath`. The empty relative path denotes the source root for directory operations. Paths use forward slash separators. Platform failures return a stable code and a message. The existing API and Room schema remain compatible.

| Methods | Main arguments and response |
|---|---|
| `files.list`, `files.stat` | List accepts `sortBy`, `ascending`, `query`, `offset`, `limit`, `showHidden`, `showDependencies`. Returns entries and `hasMore`. Stat returns one entry. |
| `files.readText`, `files.revision`, `files.preview` | Text returns content and SHA-256 revision. Revision avoids transferring text. Preview returns bounded text, image bytes, hexadecimal sample or metadata. |
| `files.writeText` | `content`, `expectedRevision`, `editLimit`, `overwrite`, `retainVersions`, `restartAfterSave`. Returns new revision and whether bytes changed. |
| `files.create`, `files.createDirectory` | File creation takes optional initial `content`. Names already in use return a conflict. |
| `files.rename`, `files.copy`, `files.move`, `files.duplicate`, `files.delete` | Rename takes `name`; copy and move take `destinationDirectory` and optional `paths`. Delete takes optional `paths`. Conflict policies are `replace`, `keepBoth`, `skip`, `cancel`. |
| `files.pick`, `files.import` | Picker modes are `single`, `multiple`, `zip`, `tree`. Import takes the selected `uris`, `mode`, and `conflict`. |
| `files.exportDestination`, `files.export`, `files.share` | Export accepts its selected `uri`. Export and share accept `paths`, `zip`, `includeSensitive`, `includeConfig`. |
| `files.search`, `files.replacePreview`, `files.replaceApply` | `query`, `caseSensitive`, `wholeWord`, optional comma-separated `extensions`. Replacement takes `replacement`, the preview rows including revisions, and `confirmed` for apply. |
| `files.trash.list/restore/delete`, `files.versions.list/read/restore/delete` | Version listing can filter by path. Recovery actions take `recordId`, restores take `conflict`, permanent deletion requires `confirmed`. |
| `files.settings`, `files.watch.start`, `files.watch.stop` | Read or write `restartMode`, `versionCount` and `trashMiB`. The watcher operations select watch or manual mode. |
| `editor.session.load/save`, `editor.draft.read/write/delete` | Session holds path and cursor/scroll metadata. Draft writes take `content` and `expectedRevision`. |
| `editor.validate`, `editor.format` | Takes bounded document content. Validate returns `ok` and diagnostics. Format returns formatted JSON. |
| `files.job`, `files.cancel` | Query or request cancellation by client-supplied `jobId`. Report includes state, counters and completed paths. |

The project event channel publishes file creation, change, move, rename, delete, conflict, operation progress and completion, draft recovery and dependency invalidation. Payloads omit source text. Views refresh on snapshot reconciliation. Cooperative cancellation checks data chunks and entries. An individual committed source write completes atomically. Partial output from an interrupted external SAF provider may have to be removed at the destination.

Errors include `FILE_NOT_FOUND`, `PATH_OUTSIDE_PROJECT`, `FILE_ALREADY_EXISTS`, `FILE_PERMISSION_DENIED`, `FILE_TOO_LARGE`, `FILE_CONFLICT`, `FILE_BUSY`, `FILE_BINARY`, `FILE_ENCODING_UNSUPPORTED`, `FILE_STORAGE_FULL`, `FILE_OPERATION_FAILED`, `SYMLINK_UNSUPPORTED`, `INVALID_FILENAME`, `PROJECT_NOT_FOUND` and `FILE_CANCELLED`.
