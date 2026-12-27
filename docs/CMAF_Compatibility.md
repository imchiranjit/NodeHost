# CMAF compatibility

HLS fragmented MP4 and MPEG-DASH fragmented MP4 produce their own initialization and fragment files. The combined job runs each packager independently with the same source selection and ladder.

Shared segment output remains disabled. Before using a common set of segments, it would need independent HLS and DASH playback, synchronized timestamps and random access points, compatible codec profiles, and verification of initialization and fragment structure. CMAF conformance and shared-storage savings have no measured result.

The pinned FFmpeg DASH muxer exposes an `hls_playlist` option that can emit companion HLS playlists. NodeHost uses its independent HLS path to retain the MPEG-TS choice and its tested WebVTT rendition workflow. The companion-manifest path has no cross-client conformance result in this release.
