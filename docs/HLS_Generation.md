# HLS generation

HLS VOD generation writes a master playlist and one or more video media playlists. It supports MPEG-TS and fragmented MP4 segments. A single representation produces one video variant. With alternate audio, the master refers to audio media playlists in a named rendition group and marks the selected default. Selected compatible text subtitles can be converted to WebVTT and referenced by the master.

Use the HLS inspector to review variant attributes, renditions, segment durations, initialization references and media playlist paths. Serving defaults to localhost. Export the generated directory as a ZIP when transferring to another authorized host.

The Android acceptance report separates manifest validation, actual playback, and measured switching behavior. [Device results](Device_Test_Results_V0.9.0.md)

The pinned HLS muxer exposes playlist retention and segment deletion through `hls_list_size` and `delete_segments`. These are starting points for a future live workflow. Window rollover, recovery after input loss, live-edge playback and low-latency behavior remain unverified.
