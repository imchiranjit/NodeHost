# Adaptive streaming architecture

NodeHost runs a shared preflight for HLS VOD and static MPEG-DASH. It probes the source, selects audio/text streams, validates the ladder against display dimensions, configures segment cadence and supervises the FFmpeg processes.

The software ladder uses OpenH264 with a common frame rate and forced segment keyframes across video representations. Audio tracks are encoded separately in AAC as selected. Stream copy is available for compatible inputs and uses the source keyframes. The combined operation publishes one verified directory with separate HLS and DASH subdirectories.

The generator supports static outputs. Live input, low latency, hardware encoding and shared CMAF segments remain experimental or unavailable. [HLS](HLS_Generation.md) · [MPEG-DASH](MPEG_DASH_Generation.md) · [Manifest validation](Streaming_Manifest_Validation.md)
