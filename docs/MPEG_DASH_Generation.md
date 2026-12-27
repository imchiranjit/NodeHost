# MPEG-DASH generation

DASH VOD generation writes a static MPD, initialization segments and timed media segments. NodeHost supplies video representations and independent audio adaptation sets. The MPD records codecs, dimensions, frame rate, language, bitrate and each `SegmentTemplate` and `SegmentTimeline`.

Fragmented MP4 is the default. The WebM stream-copy mode requires VP8 or VP9 with compatible Opus or Vorbis tracks. Embedded DASH subtitle adaptation sets are unavailable with the packaged muxer workflow. Generate a separate HLS job when WebVTT rendition support is needed.

Use the inspector to verify template expansion and local references. [Validation rules](Streaming_Manifest_Validation.md) · [Device results](Device_Test_Results_V0.9.0.md)

The pinned DASH muxer exposes `window_size`, `streaming`, and `ldash`. NodeHost uses its static VOD workflow and has no physical acceptance for dynamic MPDs, live edges, or low-latency DASH.
