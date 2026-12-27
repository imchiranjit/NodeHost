# Astrio integration

Start local serving on a completed HLS output and copy its master playlist URL into Astrio's authorized stream source. Both apps can use loopback on the same device when the client build permits local HTTP. Enable LAN serving explicitly for a player on a different device and share the displayed LAN URL on a trusted network.

For sprite previews, use the URL for the generated `sprite.vtt` as Astrio's thumbnail VTT URI. Keep the sprite image at the relative name referenced by the cues. For HLS, choose Auto or a concrete quality supported by the platform and test audio, captions, seeking and thumbnails separately.

The inspected Astrio Flutter mobile adapter passes an explicit HLS format hint to its video controller. A DASH URL needs a client integration that selects the MPEG-DASH format. Preserve Astrio’s separate repository when testing. [Physical compatibility results](Device_Test_Results_V0.9.0.md)

The stock Astrio example at commit `2e4bdb9427238d546221edee347437657ca5bcd5` was built and tried on Android 13. For a NodeHost loopback URL it returned `CleartextNotPermittedException`. A client may opt in to cleartext for the literal loopback host in a debug test configuration, or use a properly trusted HTTPS endpoint. Keep TLS certificate verification enabled. The Astrio source repository was unchanged.

A test-only copy of the same Astrio example, using a debug network policy restricted to `127.0.0.1`, rendered and played the NodeHost HLS fixture on the phone. The copy was built outside the Astrio repository. Quality and audio/subtitle controls appeared. The complete Astrio switching, caption, and VTT sprite acceptance matrix remains open.

The same loopback debug copy then received a valid MPD from NodeHost. Its explicit HLS adapter failed with a parser error expecting an EXTM3U header. Independent Media3 passed the same DASH generation workflow. The stock Astrio APK was restored after testing.
