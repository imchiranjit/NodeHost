package com.nodehost.media

internal object StremioCompatibility {
    fun request(method: String): Map<String, Any?> = when (method) {
        "inspect", "status" -> mapOf(
            "status" to "UNTESTED",
            "distribution" to "Official Stremio streaming server desktop bundle",
            "version" to "4.23.0",
            "sha256" to "0a69dfdac6e08845bac3c33fe89c25f14c8c299d8f2bb2744576495a60dc43e8",
            "compatibleProfile" to false,
            "diagnostic" to "The desktop bundle listens without a host restriction and registers a proxy. A supported loopback-only profile has not been established.",
            "ffmpegVariable" to "FFMPEG_BIN",
            "ffprobeVariable" to "FFPROBE_BIN",
            "storageVariable" to "APP_PATH",
        )
        "configure" -> throw MediaFailure("STREMIO_DEPENDENCY_INCOMPATIBLE", "This bundle has no verified loopback-only NodeHost project profile.")
        else -> throw MediaFailure("MEDIA_INPUT_INVALID", "Unknown Stremio compatibility operation.")
    }
}
