# Media codec capabilities

The Android executables report their actual registration tables in Media Tools. The packaged build also includes the configuration and enabled components in `assets/runtime/media/manifest.json`.

| Category | Included |
| --- | --- |
| Video decoders | H.264, HEVC, VP8, VP9, MPEG-2 video, MPEG-4 Part 2, H.263, MJPEG, PNG |
| Video encoders | Software H.264 through OpenH264, MPEG-4 Part 2, H.263, MJPEG, PNG |
| Audio decoders | AAC, MP3, Opus, Vorbis, FLAC, AC-3, E-AC-3 and selected PCM encodings |
| Audio encoders | AAC, FLAC, AC-3, E-AC-3, 16- and 24-bit signed little-endian PCM |
| Text subtitle codecs | SubRip, WebVTT, ASS/SSA and MOV text |
| Adaptive output muxers | HLS and MPEG-DASH |
| FFmpeg file protocols | file, pipe and fd |
| Hardware acceleration | The Android runtime reports an empty list |

MP4/MOV, Matroska/WebM, AVI, MPEG-TS, WAV, MP3, FLAC, Ogg and other selected formats are listed independently by mux and demux support. A muxer can support a format via stream copy when a corresponding encoder is unavailable. AV1, software HEVC/VP8/VP9 encoding, MP3 encoding, Opus encoding, bitmap subtitle OCR and hardware codecs are unavailable in this build. Managed jobs narrow the set of accepted input containers to self-contained files.

[Exact build inputs](FFmpeg_Android_Build.md) · [Verified device paths](Device_Test_Results_V0.9.0.md)
