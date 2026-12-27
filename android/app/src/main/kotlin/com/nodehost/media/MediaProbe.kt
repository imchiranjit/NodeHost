package com.nodehost.media

import org.json.JSONObject
import java.io.File

internal data class MediaTrack(
    val index: Int,
    val type: String,
    val codec: String,
    val language: String?,
    val default: Boolean,
    val width: Int,
    val height: Int,
    val rotation: Int,
)

internal class MediaMetadata(val document: JSONObject) {
    val seconds = document.optJSONObject("format")?.optString("duration")?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it > 0 }
    val tracks: List<MediaTrack> = document.optJSONArray("streams")?.let { streams ->
        (0 until streams.length()).map { index ->
            val stream = streams.getJSONObject(index)
            val sideData = stream.optJSONArray("side_data_list")
            val rotation = (0 until (sideData?.length() ?: 0)).firstNotNullOfOrNull {
                sideData?.optJSONObject(it)?.optString("rotation")?.toIntOrNull()
            } ?: stream.optJSONObject("tags")?.optString("rotate")?.toIntOrNull() ?: 0
            MediaTrack(
                stream.getInt("index"), stream.getString("codec_type"), stream.optString("codec_name"),
                stream.optJSONObject("tags")?.optString("language")?.takeIf { it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8}){0,3}")) },
                stream.optJSONObject("disposition")?.optInt("default") == 1,
                stream.optInt("width"), stream.optInt("height"), rotation,
            )
        }
    }.orEmpty()
    val video get() = tracks.firstOrNull { it.type == "video" && it.height > 0 && it.width > 0 }
}

internal object MediaProbe {
    // Managed tools accept self-contained media. Playlist and image-sequence demuxers are
    // omitted from this allowlist. MOV external data references are disabled by upstream default.
    val inputOptions = listOf(
        "-protocol_whitelist", "file",
        "-format_whitelist", "mov,matroska,webm,avi,mpegts,mpeg,mpegvideo,mp3,aac,wav,flac,ogg,ac3,eac3,h264,hevc,srt,webvtt,ass,ivf",
        "-probesize", "16777216", "-analyzeduration", "10000000", "-max_streams", "32",
    )

    fun read(execute: (Boolean, List<String>) -> MediaResult, input: File): MediaMetadata {
        val result = execute(true, listOf("-v", "error", "-max_alloc", "134217728") + inputOptions +
            listOf("-show_format", "-show_streams", "-show_chapters", "-of", "json", "-i", input.path))
        if (result.exitCode != 0) throw MediaFailure(
            "MEDIA_PROBE_FAILED", "FFprobe could not read the input. Select a supported, self-contained media file.", result.exitCode,
        )
        val json = runCatching { JSONObject(result.stdout) }.getOrElse {
            throw MediaFailure("MEDIA_PROBE_FAILED", "FFprobe returned invalid metadata.")
        }
        json.optJSONObject("format")?.put("filename", input.name)
        val metadata = MediaMetadata(json)
        if (metadata.tracks.isEmpty())
            throw MediaFailure("MEDIA_FORMAT_UNSUPPORTED", "The input has no readable video, audio or subtitle streams.")
        return metadata
    }
}
