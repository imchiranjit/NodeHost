# Storage analysis

The Storage tab starts one cancellable background scan of app-owned roots. The traversal is bounded and skips symbolic links. It checks regular files with no-follow stat and counts hard-linked files once. Unreadable entries and traversal limits produce a partial estimate. The result describes apparent file bytes. Filesystem allocation, compression and shared blocks can produce a different physical disk cost.

Categories include project source, dependencies, lockfiles, npm cache, server and tunnel storage, file versions, trash, drafts, runtime assets, temporary files and managed metadata. Monitoring shares the NodeHost database, so the database and journals have one category. The reported free space describes the volume holding the app's private files.

NodeHost caches the last completed scan in the native process. Project, file and package operations invalidate cached observations. The configurable freshness interval also flags aged results. The UI links to the existing cache, file recovery and log management actions. Scanning itself leaves existing files intact.
