# Streaming manifest validation

The HLS parser checks headers, VOD end markers, variant and rendition declarations, segment durations, initialization references, local file containment and relative URLs. The DASH parser requires a static MPD with one period, expands numbered or time-based templates and finite timelines, verifies all initialization and media references, and compares rendition durations.

The inspectors bound manifest sizes and reference counts. DASH parsing rejects DTDs and entity declarations before parsing, blocks external entity resolution, and ignores schema locations. Remote, absolute and traversing segment references fail validation. Neither inspector fetches resources.

A parser pass establishes manifest and reference validity for the managed layout. Physical playback and quality switching have separate results. [Device tests](Device_Test_Results_V0.9.0.md)
