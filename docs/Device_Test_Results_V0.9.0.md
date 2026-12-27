# NodeHost 0.9.0 device acceptance

The ARM64 debug candidate was installed in place on a physical Xiaomi 2201116PI running Android 13/API 33 with 4 KiB pages. The original pre-upgrade fingerprints were saved in `.verification/v0.9.0-pre-upgrade.json` and matched the previous acceptance capture byte for byte. The initial executable probe also matched that fingerprint file. The schema-10 upgrade retained the three original projects, all 605 source hashes, 8,521 extracted npm hashes and all seven prior native runtime checksums. Both executables reported FFmpeg 8.0.3 when run under the app UID.

The managed acceptance used synthetic video, silence and text captions. Media3 1.9.2 rendered the independent HLS and DASH streams, sought to four seconds and switched from 180p to 96p on both formats. A separate Media3 run switched automatically from 96p to 180p to respond to a controlled change in its bandwidth estimate. It exposed two audio tracks in both presentations and a WebVTT text track in the separate MPEG-TS HLS presentation. See [measured performance](Media_Performance.md). A physical MediaStore content URI round trip independently verified staged import and JSON export. End-to-end Documents picker automation did not complete for the workstation-pushed fixture.

| # | Acceptance check | Outcome | Evidence |
| ---: | --- | --- | --- |
| 1 | Android FFmpeg | PASSED | Installed APK executable reported 8.0.3 under the app UID. |
| 2 | Android FFprobe | PASSED | Installed APK executable reported 8.0.3 under the app UID. |
| 3 | Runtime capabilities | PASSED | Device queries and managed table checks identified OpenH264 and both muxers. Hardware list was empty. |
| 4 | PTY command resolution | PASSED | Project terminal resolved FFmpeg and FFprobe and interrupted active FFmpeg with Ctrl+C. |
| 5 | Node child processes | PASSED | Managed fixture passed absolute and PATH spawning, `execFile`, and ESM import of `node:child_process`. |
| 6 | Metadata | PASSED | The managed probe identified the four fixture tracks. |
| 7 | Remux | PASSED | Managed Matroska stream-copy output passed probe. |
| 8 | Transcode | PASSED | Managed 120p software H.264 output passed probe. |
| 9 | Audio extraction | PASSED | Selected audio track converted to WAV. |
| 10 | Subtitle extraction | PASSED | Selected SubRip stream converted to WebVTT. |
| 11 | Thumbnail | PASSED | Generated JPEG at a selected timestamp. |
| 12 | Sprite and VTT | PASSED | Android decoded sprite bounds and HTTP served the VTT with tile coordinates. |
| 13 | Invalid media | PASSED | Invalid fixture yielded `MEDIA_PROBE_FAILED`. |
| 14 | HLS VOD | PASSED | Master and media playlists validated. |
| 15 | HLS segment formats | PASSED | fMP4 and MPEG-TS generated and played. |
| 16 | HLS variants | PASSED | Two video variants in both HLS test outputs. |
| 17 | HLS audio and subtitles | PASSED | Media3 exposed two alternate audio tracks and an independent WebVTT text track. |
| 18 | HLS references | PASSED | Validator resolved the full referenced set. |
| 19 | HLS playback | PASSED | Media3 rendered fMP4 and MPEG-TS video. |
| 20 | HLS seeking | PASSED | Media3 sought to four seconds and resumed. |
| 21 | HLS quality switching | PASSED | Media3 switched manually from 180p to 96p and automatically from 96p to 180p after a controlled bandwidth estimate change. |
| 22 | DASH static MPD | PASSED | Managed parser accepted the generated MPD. |
| 23 | DASH initialization and media | PASSED | Verified on device and decoded in Media3. |
| 24 | DASH representations | PASSED | Generated and played two video representations. |
| 25 | DASH adaptation sets | PASSED | One video adaptation set and two independent audio sets. |
| 26 | DASH representation metadata | PASSED | The parser validated codec, timeline, bandwidth and duration. |
| 27 | DASH audio and subtitles | PARTIAL | Two audio tracks were exposed. DASH subtitle packaging is unavailable. |
| 28 | DASH references | PASSED | Validator expanded and resolved all generated media paths. |
| 29 | DASH playback | PASSED | Media3 rendered video. |
| 30 | DASH seeking | PASSED | Media3 sought to four seconds and resumed. |
| 31 | DASH quality switching | PASSED | Media3 switched manually from 180p to 96p and automatically from 96p to 180p after a controlled bandwidth estimate change. |
| 32 | HLS and DASH together | PASSED | Both formats generated and validated in one managed job. |
| 33 | Shared segments | UNTESTED | Shared output is disabled. |
| 34 | Local serving | PASSED | Both formats played over the NodeHost loopback HTTP service. |
| 35 | LAN serving | PASSED | Explicit LAN opt-in exposed the synthetic HLS output to the workstation, which retrieved the master playlist. |
| 36 | MIME types | PASSED | Device HTTP acceptance checked HLS, MPD and fMP4 segment content types. |
| 37 | Range requests | PASSED | Device received HTTP 206 for a byte range. |
| 38 | Path containment | PASSED | Encoded parent traversal rejected. Parser tests covered missing segments, link escapes and DTDs. |
| 39 | Progress | PASSED | Managed FFmpeg reported phase, processed time, speed and fraction for a known-duration fixture. |
| 40 | Cancellation | PASSED | Cancelled an active FFmpeg process. The terminal state arrived in 650 ms. |
| 41 | Incomplete outputs | PASSED | Saved incomplete files only when requested. The cancelled job published no completed media output. |
| 42 | Cache cleanup | PASSED | Confirmed per-job cleanup removed the retained temporary files. |
| 43 | Resource monitoring | PARTIAL | Generation-scoped process targets are integrated. Sustained media CPU and RSS sampling needs verification. |
| 44 | Activity recreation | UNTESTED | Physical media-specific recreation test pending. |
| 45 | Bounded concurrency | PASSED | A second submission was rejected with MEDIA_JOB_BUSY while the default one-job limit was active. |
| 46 | Process cleanup | PASSED | The cancelled encoder PID and start ticks were no longer present. No managed media target remained. |
| 47 | Authorized Stremio distribution | PARTIAL | Official v4.23.0 bundle inspected statically. Execution was not attempted without a verified loopback bind. |
| 48 | Stremio dependencies | PARTIAL | Bundle dependency pins and optional Android bridge location recorded. Native execution and ABI compatibility remain open. |
| 49 | Stremio streaming | UNTESTED | No verified loopback-only profile. |
| 50 | Astrio HLS | PASSED | The stock Astrio example rejects loopback HTTP. A temporary debug copy with HTTP scoped to 127.0.0.1 rendered the HLS fixture and advanced playback. |
| 51 | Astrio DASH | FAILED | The loopback-enabled Astrio example routed the MPD into its HLS parser, which expected an EXTM3U header. Independent Android Media3 DASH passed. |
| 52 | Astrio audio, subtitles and thumbnails | PARTIAL | HLS playback exposed audio/subtitle controls. Alternate track changes and VTT sprite playback were not verified in Astrio. |
| 53 | Original projects | PASSED | In-place schema-10 upgrade preserved the original three project IDs. |
| 54 | Source and configuration hashes | PASSED | Post-migration snapshots matched all 605 source hashes and three configuration hashes. |
| 55 | CommonJS, ESM and Express | PASSED | Final device local-hosting suite passed CommonJS, ESM and Express. |
| 56 | npm | PASSED | Final on-device npm install, npm ci, managed workflows and public fixture npm audit passed. Private registry authentication remains open. |
| 57 | Git | PASSED | Final device passed local refs, staging, history, conflict resolution, stash, scoped credentials and deployment regression. |
| 58 | Terminal | PASSED | Full terminal suite and five packaged PTY probes passed, including ffmpeg and ffprobe in an npm script. |
| 59 | Monitoring | PASSED | Final device monitoring suite verified CPU, RSS, health, history and resource restart. |
| 60 | File manager and editor | PASSED | Final files and editor instrumentation passed. |
| 61 | Cloudflare | UNTESTED | No public exposure performed for media testing. |
| 62 | Existing runtime checksums | PASSED | Post-migration snapshots matched all seven original runtime artifacts and 8,521 npm files. |

The following prior verification items remain open as listed in the v0.8 acceptance scope: authenticated GitHub actions, private repository cloning and HTTPS push, repository creation, live private registries, npm audit where still unavailable, simultaneous tunnel connectors, named Cloudflare routing, Cloudflare Access, physical reboot restoration, long-duration background hosting, physical 16 KiB execution, full shell job control, full VT compatibility, and managed npm workspace mutation verification. [Prior device report](Device_Test_Results_V0.8.0.md)

## Build evidence

The versioned ARM64 debug APK is `build/app/outputs/flutter-apk/app-debug.apk`. It passed APK signature, ZIP integrity, independent runtime checksum and 16 KiB alignment checks. Two independent native media builds produced matching executable, license and manifest hashes.

| New native executable | SHA-256 |
| --- | --- |
| `libffmpeg_exec.so` | `09e9fa7d64d446e55f5893c22c1270eef51278b67f91001ae4941c9fcdb8f1cb` |
| `libffprobe_exec.so` | `11fb338191952cadfcaa44ad90054427c8afac453c0d31a1d6c17c1e14f29ecf` |

The build passed 19 Flutter and 24 Kotlin tests. Flutter analysis reported informational diagnostics. Twelve host checks passed, including the two npm runner checks.

The installed version-code 9 APK matched the local APK at SHA-256 `d0d97a71d7400a84eacf4102e45261c7c95db6a2c36b8e4dde2bc3900506b2e9`. The final in-place preservation snapshot matched all pre-upgrade project, npm, terminal, Git and original runtime fingerprints.

The final APK passed eight Android instrumentation suites covering media, terminal, CommonJS/ESM/Express hosting, the advanced supervisor and migrations, Git, files/editor, npm and monitoring. Five standalone packaged PTY tests passed. No public media tunnel was created during these tests. Adaptation under an uncontrolled or changing real-world network remains open.

Additional open media verification includes Android versions beyond the tested API 33 device, physical 16 KiB execution, unshaped network adaptation, WebM DASH playback, sustained media resource policies, full Astrio track and sprite checks, and Stremio execution. Live and low-latency packaging, shared CMAF segments, embedded DASH subtitles, and automatic media cache retention are outside the verified release functionality.
