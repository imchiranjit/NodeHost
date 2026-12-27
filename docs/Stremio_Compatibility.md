# Stremio streaming server compatibility

The inspected candidate was Stremio's officially distributed desktop streaming server bundle `v4.23.0/desktop/server.js`, with SHA-256 `0a69dfdac6e08845bac3c33fe89c25f14c8c299d8f2bb2744576495a60dc43e8`. This is the packaged EngineFS server used by the Stremio ecosystem. A Stremio addon server is a different HTTP service, and a Stremio client is a player and discovery application. [Official bundle](https://dl.strem.io/server/v4.23.0/desktop/server.js) · [Official server container](https://github.com/Stremio/server-docker) · [Stremio Service](https://www.stremio.com/download-service)

Static inspection identified these configuration points.

| Component | Observed in the bundle |
| --- | --- |
| FFmpeg | `argv.ffmpeg` and `FFMPEG_BIN`, with packaged and desktop fallback paths |
| FFprobe | `argv.ffprobe` and `FFPROBE_BIN`, with packaged and desktop fallback paths |
| Storage | `APP_PATH` overrides the platform-dependent application path |
| HTTP | Main EngineFS listener starts at port 11470 with no explicit bind address. Separate branches include port fallback, a HTTPS listener, proxy, HLS and subtitle routes |
| Wrapper requirement | The embedded metadata declares Stremio Runtime 4.0 and provides no supported NodeHost Node.js version range. The packaged artifact is the entrypoint supplied by the vendor. |
| Android bridge | Conditional `process.dlopen` on Android when `LIB_NAME` is supplied |
| Torrent dependency | Bundled manifest pins the Stremio `torrent-stream` fork at `4d9eaff84e3b7a1008314daa007d5feb6fa26388` |
| Archive dependency | Bundled manifest pins the Stremio `rar5-http` fork at `7e661b7a001ba45fd6cf5edfe688f7abd1716a9c` |

**UNTESTED on NodeHost.** The stock entrypoint has no verified loopback-only profile and registers a proxy route. Startup, installed Node ABI compatibility, optional Android bridge, media subprocess invocation, cache behavior, seeking, authorized playback, and shutdown remain open. The official desktop wrapper's runtime requirements cannot be inferred from NodeHost’s separate child-process tests. The candidate bundle is not redistributed with NodeHost. The embedded package metadata has an MIT label. Distribution rights for the full vendor bundle and any platform-specific components were not verified.
