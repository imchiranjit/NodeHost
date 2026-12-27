# Media platform API

Use MethodChannel `nodehost/control/v1`. Job creation returns `jobId` and the queued state. Query `media.jobs.snapshot` with the ID to obtain native state, progress, exit status, or output. Subscribe to sequenced `nodehost/events/v1`. Reconcile from snapshots on sequence gaps and Activity recreation.

| Methods | Request and result |
| --- | --- |
| `media.runtimeInfo`, `media.capabilities`, `media.runtime.verify` | Packaged build, observed runtime registration tables, and integrity results |
| `media.inputs.pick`, `media.inputs.list`, `media.inputs.remove` | Android Documents import, managed input listing and confirmed removal by `inputId` |
| `media.probe`, `media.probe.result` | Create an inspection job and retrieve its bounded metadata by `jobId` |
| `media.convert`, `media.remux`, `media.transcode`, `media.trim` | Configure container, codecs, compatible stream mappings, filename and optional trim |
| `media.audio.extract`, `media.subtitles.extract`, `media.subtitles.convert` | Choose a compatible indexed source stream and destination format |
| `media.thumbnail.generate`, `media.thumbnail.sprite` | Timestamp or interval, dimensions and an optional sprite column count |
| `media.streaming.generate`, `media.hls.generate`, `media.dash.generate` | VOD options, segment container and cadence, audio and subtitle indices, and video representations |
| `media.streaming.inspect`, `media.streaming.validate` and HLS/DASH equivalents | Inspect or validate a completed local output |
| `media.jobs.list`, `media.jobs.snapshot`, `media.jobs.cancel`, `media.jobs.retry`, `media.jobs.history` | Lifecycle and bounded job history |
| `media.outputs.list`, `media.outputs.export`, `media.outputs.remove` | View completed outputs, export via Android Documents, and confirm removal |
| `media.serving.start`, `media.serving.status`, `media.serving.open`, `media.serving.stop` | Open a completed output on loopback by default. LAN requires `lan: true` and `confirmed: true` |
| `media.cache.info`, `media.cache.clear`, `media.cache.remove` | Apparent storage sizes and confirmed temporary file cleanup |
| `media.settings.get`, `media.settings.update` | Concurrency, encoder thread count, storage, timeout, shutdown and optional thermal stop |
| `compatibility.stremio.inspect`, `compatibility.stremio.status`, `compatibility.stremio.configure` | Selected bundle investigation and eligibility for a verified profile |

Provide either an `inputId` from the media library or a `projectId` and project-relative `path` for input. Conversion accepts typed options including `audioTracks`, `subtitleTracks`, `videoCodec`, `audioCodec`, `height`, `frameRate` and `startSeconds`/`endSeconds`. Streaming accepts a bounded `videoRepresentations` list of objects with `height` and `bitrateKbps`.

Job event names are `media.jobCreated`, `media.jobStarted`, `media.jobProgress`, `media.jobCompleted`, `media.jobFailed` and `media.jobCancelled`. Additional events describe runtime verification, cache changes, resource warnings, and streaming manifest generation and validation. Payloads do not include media bytes.
