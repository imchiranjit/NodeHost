package com.nodehost.media

import java.io.File

internal class AdaptiveStreaming(private val options: MediaOptions, private val metadata: MediaMetadata) {
    val format = options.text("format", "HLS_AND_DASH")!!
    private val segment = options.integer("segmentDurationSeconds", 1..15, 4)!!
    private val frameRate = options.integer("frameRate", 1..60, 24)!!
    private val video = metadata.video ?: invalid("Select a source with a video track.")
    private val audioTracks = metadata.tracks.filter { it.type == "audio" }
    private val audio = options.tracks("audioTracks", audioTracks, 8) ?: audioTracks.take(1)
    private val subtitleTracks = metadata.tracks.filter { it.type == "subtitle" }
    private val subtitles = if (options.flag("includeSubtitles")) options.tracks("subtitleTracks", subtitleTracks, 4)
        ?: subtitleTracks.take(4) else emptyList()
    private val audioBitrate = options.integer("audioBitrateKbps", 32..320, 128)!!
    private val defaultAudio = options.integer("defaultAudioTrack", 0..31)
    private val container = options.text("container", "FMP4")!!
    private val hlsName = MediaOptions(mapOf("filename" to options.text("hlsManifestName", "master.m3u8")))
        .outputName("master.m3u8", "m3u8")
    private val dashName = MediaOptions(mapOf("filename" to options.text("dashManifestName", "manifest.mpd")))
        .outputName("manifest.mpd", "mpd")
    val formats = when (format) {
        "HLS" -> listOf("HLS")
        "DASH" -> listOf("DASH")
        "HLS_AND_DASH" -> listOf("HLS", "DASH")
        else -> invalid("Choose HLS, MPEG-DASH, or both.")
    }
    private val duration = metadata.seconds ?: invalid("VOD packaging needs a known source duration.")
    private val copy = options.flag("streamCopy")
    private data class Rendition(val width: Int, val height: Int, val kbps: Int)
    private val ladder: List<Rendition>
    private val profile = options.text("profile", "constrained_baseline")!!

    init {
        if (options.text("mode", "VOD") != "VOD") invalid("Choose VOD. Live streaming is unavailable.")
        if (options.flag("shareCompatibleSegments")) invalid("Shared segments are unavailable.")
        if (listOf(hlsName, dashName).any { !it.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}")) })
            invalid("Use letters, digits, periods, underscores or hyphens in manifest filenames.")
        if (container !in setOf("FMP4", "MPEG_TS", "WEBM") || container == "WEBM" && formats != listOf("DASH"))
            invalid("Choose fragmented MP4, MPEG-TS for HLS, or WebM for DASH stream copy.")
        if (container == "WEBM" && !copy) invalid("WebM DASH requires existing VP8 or VP9 media in this runtime.")
        if (duration / segment > 1_800) invalid("Use a longer segment duration or trim the source to limit segment counts.")
        if (defaultAudio != null && audio.none { it.index == defaultAudio })
            invalid("Choose a default audio track from the selected tracks.")
        if (subtitles.isNotEmpty() && "DASH" in formats)
            invalid("Embedded subtitle adaptation sets are unavailable for MPEG-DASH in this build. Generate HLS separately to include subtitles.")
        if (subtitles.any { it.codec !in setOf("subrip", "webvtt", "mov_text", "ass", "ssa", "text") })
            invalid("Choose text subtitles for WebVTT renditions.")
        if (profile !in setOf("constrained_baseline", "main", "high")) invalid("Choose an OpenH264 profile.")
        val displayHeight = if (kotlin.math.abs(video.rotation % 180) == 90) video.width else video.height
        val requested = options.list("videoRepresentations", 4)?.map {
            val item = MediaOptions(it as? Map<*, *> ?: invalid("Enter a height and bitrate for each representation."))
            val height = item.integer("height", 64..2160) ?: invalid("Enter a height for each representation.")
            val kbps = item.integer("bitrateKbps", 64..25_000) ?: invalid("Enter a bitrate for each representation.")
            if (height > displayHeight && !options.flag("allowUpscale")) invalid("Choose a height within the source resolution.")
            val (width, actualHeight) = MediaOperations.dims(video, height, options.flag("allowUpscale"))
            Rendition(width, actualHeight, kbps)
        }
        val (width, height) = MediaOperations.dims(video, minOf(720, displayHeight))
        ladder = requested ?: listOf(Rendition(width, height, if (height >= 720) 2500 else 900))
        if (ladder.isEmpty() || ladder.distinctBy { it.height }.size != ladder.size)
            invalid("Choose one to four distinct video heights.")
        val segmentEstimate = kotlin.math.ceil(duration / segment).toLong() * (ladder.size + audio.size + subtitles.size) * formats.size
        if (segmentEstimate > 12_000) invalid("Reduce the number of renditions or increase the segment duration.")
        if (copy) {
            if (requested != null || ladder.size != 1) invalid("Stream copy keeps the source resolution and bitrate.")
            val codecs = if (container == "WEBM") setOf("vp8", "vp9") else setOf("h264")
            if (video.codec !in codecs || audio.any { it.codec !in if (container == "WEBM") setOf("opus", "vorbis") else setOf("aac") })
                invalid("The input codecs are incompatible with the selected stream-copy format.")
        }
    }

    fun generate(input: File, root: File, threads: Int, encoders: Set<String>,
                 execute: (String, List<String>, Int, Int) -> Unit): List<File> {
        if (!copy) {
            MediaOperations.verifyEncoder("libopenh264", "video", encoders)
            if (audio.isNotEmpty()) MediaOperations.verifyEncoder("aac", "audio", encoders)
        }
        return formats.mapIndexed { phase, type ->
            val folder = File(root, type.lowercase(java.util.Locale.ROOT)).apply { check(mkdir()) }
            val manifest = File(folder, if (type == "HLS") hlsName else dashName)
            val args = buildList {
                addAll(MediaOperations.prefix(input, threads))
                ladder.forEachIndexed { index, rendition ->
                    addAll(listOf("-map", "0:${video.index}", "-c:v:$index", if (copy) "copy" else "libopenh264"))
                    if (!copy) {
                        addAll(listOf("-filter:v:$index", "fps=$frameRate,scale=${rendition.width}:${rendition.height}",
                            "-pix_fmt:v:$index", "yuv420p", "-b:v:$index", "${rendition.kbps}k", "-g:v:$index", (segment * frameRate).toString(),
                            "-force_key_frames:v:$index", "expr:gte(t,n_forced*$segment)",
                            "-profile:v:$index", profile, "-rc_mode:v:$index", "bitrate", "-threads:v:$index", threads.toString()))
                    }
                }
                audio.forEachIndexed { index, track ->
                    addAll(listOf("-map", "0:${track.index}", "-c:a:$index", if (copy) "copy" else "aac"))
                    if (!copy) addAll(listOf("-b:a:$index", "${audioBitrate}k", "-ac:a:$index", "2", "-ar:a:$index", "48000"))
                    track.language?.let { addAll(listOf("-metadata:s:a:$index", "language=$it")) }
                    addAll(listOf("-disposition:a:$index", if (chosenDefault() == track.index) "default" else "0"))
                }
                if (type == "HLS") addAll(hlsArgs(folder))
                else addAll(dashArgs(manifest))
            }
            execute(type, args, phase, formats.size)
            if (type == "HLS" && subtitles.isNotEmpty()) addSubtitles(input, folder, manifest, threads, execute, phase)
            manifest
        }
    }

    private fun chosenDefault() = defaultAudio ?: audio.firstOrNull { it.default }?.index ?: audio.firstOrNull()?.index

    private fun hlsArgs(folder: File): List<String> {
        val fmp4 = container == "FMP4"
        val variants = ladder.indices.map { "v:$it,name:video$it" + if (audio.isEmpty()) "" else ",agroup:audio" } +
            audio.mapIndexed { index, track ->
                "a:$index,agroup:audio,name:audio$index,default:${if (track.index == chosenDefault()) "yes" else "no"}" +
                    (track.language?.let { ",language:$it" } ?: "")
            }
        return buildList {
            addAll(listOf("-f", "hls", "-hls_time", segment.toString(), "-hls_playlist_type", "vod",
                "-hls_flags", "independent_segments", "-hls_segment_type", if (fmp4) "fmp4" else "mpegts"))
            if (fmp4) addAll(listOf("-hls_fmp4_init_filename", "init-%v.mp4"))
            addAll(listOf("-hls_segment_filename", File(folder, "%v-%05d.${if (fmp4) "m4s" else "ts"}").path,
                "-master_pl_name", hlsName, "-var_stream_map", variants.joinToString(" "), File(folder, "%v.m3u8").path))
        }
    }

    private fun dashArgs(manifest: File): List<String> {
        val adaptations = listOf("id=0,streams=v") + audio.indices.map { "id=${it + 1},streams=${ladder.size + it}" }
        return listOf("-f", "dash", "-dash_segment_type", if (container == "WEBM") "webm" else "mp4",
            "-seg_duration", segment.toString(), "-use_template", "1", "-use_timeline", "1",
            "-adaptation_sets", adaptations.joinToString(" "), manifest.path)
    }

    private fun addSubtitles(input: File, folder: File, master: File, threads: Int,
                             execute: (String, List<String>, Int, Int) -> Unit, phase: Int) {
        val defaultSubtitle = subtitles.firstOrNull { it.default }?.index
        val lines = subtitles.mapIndexedNotNull { index, track ->
            val name = "subtitle$index"
            val file = File(folder, "$name.vtt")
            execute("HLS", MediaOperations.prefix(input, threads) + listOf("-map", "0:${track.index}", "-c:s", "webvtt",
                "-f", "webvtt", file.path), phase, formats.size)
            if (file.length() > 512 * 1024L) invalid("The subtitle rendition exceeds the supported size.")
            val vtt = file.readText()
            if (!vtt.contains("-->")) {
                file.delete()
                return@mapIndexedNotNull null
            }
            val targetDuration = kotlin.math.ceil(duration).toLong()
            File(folder, "$name.m3u8").writeText("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$targetDuration\n" +
                "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:$duration,\n$name.vtt\n#EXT-X-ENDLIST\n")
            val lang = track.language?.let { ",LANGUAGE=\"$it\"" } ?: ""
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"Subtitle ${index + 1}\",DEFAULT=${if (track.index == defaultSubtitle) "YES" else "NO"},AUTOSELECT=YES$lang,URI=\"$name.m3u8\""
        }
        if (lines.isNotEmpty()) {
            val original = master.readLines()
            master.writeText(original.take(1).plus(lines).plus(original.drop(1).map {
                if (it.startsWith("#EXT-X-STREAM-INF:")) "$it,SUBTITLES=\"subs\"" else it
            }).joinToString("\n", postfix = "\n"))
        }
    }

    companion object {
        private fun invalid(message: String): Nothing = throw MediaFailure("STREAMING_REPRESENTATION_INVALID", message)
    }
}
