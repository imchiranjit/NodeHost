# Media Tools

Open **Media Tools** from the dashboard and import a local file using Android Documents, or select a project and enter a path relative to its source directory. Run **Inspect media** to see streams, indices, duration, chapters and tags. Export the probe result as JSON from the completed output.

For stream copy, choose **Remux** or **Trim** and select a compatible container. For conversion, choose an available encoder and supply the desired resolution, bitrate, and audio tracks. Stream-copy trims follow source packet and keyframe boundaries. Choose a timestamp for a thumbnail or an interval for the sprite and its WebVTT map.

Streaming jobs generate HLS, DASH or both. Use the source stream indices from the inspector when selecting audio or subtitles. Completed outputs can be inspected, exported through Android Documents or served locally. Directory outputs export as ZIP archives with relative references intact.

Storage shows apparent bytes in imported files, generated outputs and temporary data. Clearing temporary files retains imported sources and completed outputs. Remove individual entries from their lists. Resource controls are available under **Media job limits**.

The managed import and export paths were exercised using a real Android MediaStore content provider. See the [device results](Device_Test_Results_V0.9.0.md) for the separate Documents picker check.
