# Streaming player compatibility

Media Tools can copy an authorized HLS playlist or MPEG-DASH MPD URL. Use a client that supports the corresponding manifest format. Localhost URLs work on the phone running NodeHost; a separate device uses an explicitly enabled LAN address. Export bundles include manifests and relative media paths.

HLS and DASH validation check generated files and references independently. Client playback, seek, track selection, and automatic representation changes are separate acceptance checks. See the device report for the tested client and limits. [Physical acceptance](Device_Test_Results_V0.9.0.md) · [Astrio integration](Astrio_Integration.md)

The Android Media3 acceptance independently rendered HLS and DASH on the phone. It sought to four seconds, applied a manual 180p-to-96p override, and switched automatically from 96p to 180p in a test that controlled the player's bandwidth estimate. That test verifies the player's response to an estimate change. It does not measure network throughput or establish behavior on an unstable connection.
