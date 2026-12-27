package com.nodehost.media

import com.nodehost.files.ProjectPathResolver
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class MediaOptions(private val values: Map<*, *>) {
    fun text(key: String, default: String? = null, maximum: Int = 160): String? {
        if (!values.containsKey(key)) return default
        return (values[key] as? String)?.takeIf { it.length in 1..maximum && it.none(Char::isISOControl) }
            ?: invalid("Enter a valid $key.")
    }

    fun integer(key: String, range: IntRange, default: Int? = null): Int? {
        if (!values.containsKey(key)) return default
        val number = values[key] as? Number
        val value = number?.toDouble()
        return value?.takeIf { it.isFinite() && it == it.toInt().toDouble() && it.toInt() in range }?.toInt()
            ?: invalid("$key must be between ${range.first} and ${range.last}.")
    }

    fun decimal(key: String, range: ClosedFloatingPointRange<Double>, default: Double? = null): Double? {
        if (!values.containsKey(key)) return default
        return (values[key] as? Number)?.toDouble()?.takeIf { it.isFinite() && it in range }
            ?: invalid("$key must be between ${range.start} and ${range.endInclusive}.")
    }

    fun flag(key: String, default: Boolean = false): Boolean =
        if (values.containsKey(key)) values[key] as? Boolean ?: invalid("Choose a valid $key option.") else default

    fun list(key: String, max: Int): List<*>? {
        if (!values.containsKey(key)) return null
        return (values[key] as? List<*>)?.takeIf { it.size <= max } ?: invalid("Select at most $max values for $key.")
    }

    fun tracks(key: String, available: List<MediaTrack>, max: Int): List<MediaTrack>? =
        list(key, max)?.map { item ->
            val index = (item as? Number)?.toDouble() ?: invalid("Select valid $key.")
            available.firstOrNull { it.index.toDouble() == index } ?: invalid("A selected track is missing or has the wrong type.")
        }?.also { if (it.distinctBy(MediaTrack::index).size != it.size) invalid("Select each track once.") }

    fun outputName(default: String, extension: String): String = text("filename", default, 100)!!.also {
        ProjectPathResolver.name(it)
        if (it.startsWith('.') || !it.endsWith(".$extension", ignoreCase = true))
            invalid("Use a filename ending in .$extension.")
    }

    private fun invalid(message: String): Nothing = throw MediaFailure("MEDIA_INPUT_INVALID", message)
}

internal object MediaOperations {
    private data class Container(val muxer: String, val extension: String, val codecs: Map<String, Set<String>>? = null)

    private val containers = mapOf(
        "mp4" to Container("mp4", "mp4", mapOf("video" to setOf("h264", "hevc", "mpeg4", "av1", "mjpeg"),
            "audio" to setOf("aac", "mp3", "ac3", "eac3", "opus"), "subtitle" to setOf("mov_text"))),
        "mov" to Container("mov", "mov", mapOf("video" to setOf("h264", "hevc", "mpeg4", "mjpeg"),
            "audio" to setOf("aac", "mp3", "ac3", "eac3", "pcm_s16le", "pcm_s24le"), "subtitle" to setOf("mov_text"))),
        "mkv" to Container("matroska", "mkv"),
        "webm" to Container("webm", "webm", mapOf("video" to setOf("vp8", "vp9", "av1"),
            "audio" to setOf("opus", "vorbis"), "subtitle" to setOf("webvtt"))),
        "ts" to Container("mpegts", "ts", mapOf("video" to setOf("h264", "hevc", "mpeg2video", "mpeg4"),
            "audio" to setOf("aac", "mp3", "ac3", "eac3"))),
        "avi" to Container("avi", "avi", mapOf("video" to setOf("mpeg4", "mjpeg", "h264"),
            "audio" to setOf("mp3", "ac3", "pcm_s16le"))),
        "wav" to Container("wav", "wav", mapOf("audio" to setOf("pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le"))),
        "aac" to Container("adts", "aac", mapOf("audio" to setOf("aac"))),
        "mp3" to Container("mp3", "mp3", mapOf("audio" to setOf("mp3"))),
        "flac" to Container("flac", "flac", mapOf("audio" to setOf("flac"))),
        "ogg" to Container("ogg", "ogg", mapOf("audio" to setOf("opus", "vorbis", "flac"))),
        "ac3" to Container("ac3", "ac3", mapOf("audio" to setOf("ac3"))),
        "eac3" to Container("eac3", "eac3", mapOf("audio" to setOf("eac3"))),
        "srt" to Container("srt", "srt", mapOf("subtitle" to setOf("subrip"))),
        "vtt" to Container("webvtt", "vtt", mapOf("subtitle" to setOf("webvtt"))),
        "ass" to Container("ass", "ass", mapOf("subtitle" to setOf("ass", "ssa"))),
    )

    data class Plan(val arguments: List<String>, val output: String, val duration: Double?, val sprite: Sprite? = null)

    fun convert(operation: String, options: MediaOptions, metadata: MediaMetadata, input: File,
                stage: File, encoders: Set<String>, threads: Int): Plan {
        val audioOnly = operation == "audio.extract"
        val subtitlesOnly = operation.startsWith("subtitles.")
        val copy = operation in setOf("remux", "trim")
        val defaultContainer = when {
            audioOnly -> "aac"
            subtitlesOnly -> "vtt"
            else -> "mp4"
        }
        val container = containers[options.text("container", defaultContainer)] ?: unsupported("Choose a supported output container.")
        val video = metadata.tracks.filter { it.type == "video" }
        val audio = metadata.tracks.filter { it.type == "audio" }
        val subtitles = metadata.tracks.filter { it.type == "subtitle" }
        val selectedVideo = if (audioOnly || subtitlesOnly || container.codecs?.containsKey("video") == false) emptyList() else video.take(1)
        val selectedAudio = if (subtitlesOnly || container.codecs?.containsKey("audio") == false) emptyList()
            else options.tracks("audioTracks", audio, 8) ?: if (audioOnly) audio.take(1) else audio.take(8)
        val selectedSubtitles = if (audioOnly || !subtitlesOnly && !options.flag("includeSubtitles")) emptyList()
            else options.tracks("subtitleTracks", subtitles, 8) ?: if (subtitlesOnly) subtitles.take(1) else subtitles.take(8)
        if (selectedVideo.isEmpty() && selectedAudio.isEmpty() && selectedSubtitles.isEmpty()) unsupported("Select a compatible input stream.")
        if (audioOnly && selectedAudio.size != 1 || subtitlesOnly && selectedSubtitles.size != 1)
            unsupported("Select one track for extraction.")
        val videoEncoder = options.text("videoCodec", if (copy) "copy" else "libopenh264")!!
        val audioEncoder = options.text("audioCodec", when {
            copy -> "copy"
            container.extension == "wav" -> "pcm_s16le"
            container.extension == "flac" -> "flac"
            container.extension in setOf("ac3", "eac3") -> container.extension
            container.extension in setOf("mp3", "webm", "ogg") -> "copy"
            else -> "aac"
        })!!
        val subtitleEncoder = options.text("subtitleCodec", when {
            container.extension == "vtt" -> "webvtt"
            container.extension == "srt" -> "subrip"
            container.extension == "ass" -> "ass"
            copy || container.extension == "mkv" -> "copy"
            container.extension in setOf("mp4", "mov") -> "mov_text"
            else -> "webvtt"
        })!!
        if (copy && (selectedVideo.isNotEmpty() && videoEncoder != "copy" ||
                selectedAudio.isNotEmpty() && audioEncoder != "copy" || selectedSubtitles.isNotEmpty() && subtitleEncoder != "copy"))
            unsupported("Select a conversion job to change the codec.")
        val outputs = listOf(selectedVideo to videoEncoder, selectedAudio to audioEncoder, selectedSubtitles to subtitleEncoder)
        for ((tracks, encoder) in outputs) {
            if (tracks.isEmpty()) continue
            verifyEncoder(encoder, tracks.first().type, encoders)
            for (track in tracks) {
                val codec = when (encoder) {
                    "copy" -> track.codec
                    "libopenh264" -> "h264"
                    else -> encoder
                }
                if (container.codecs != null && codec !in container.codecs[track.type].orEmpty())
                    unsupported("The ${container.extension} container cannot store $codec as a ${track.type} track. Choose a compatible codec or container.")
                if (track.type == "subtitle" && encoder != "copy" && track.codec !in setOf("ass", "ssa", "subrip", "webvtt", "mov_text", "text"))
                    unsupported("Only compatible text subtitle tracks can be converted.")
            }
        }

        val start = options.decimal("startSeconds", 0.0..86400.0, 0.0)!!
        val end = options.decimal("endSeconds", 0.0..86400.0)
        if (end != null && end <= start || metadata.seconds?.let { start >= it } == true)
            throw MediaFailure("MEDIA_INPUT_INVALID", "Choose trim points within the source duration.")
        val duration = listOfNotNull(end?.minus(start), metadata.seconds?.minus(start)).minOrNull()
        val output = options.outputName("output.${container.extension}", container.extension)
        val args = buildList {
            addAll(prefix(input, threads))
            if (start > 0) addAll(listOf("-ss", start.toString()))
            if (end != null) addAll(listOf("-t", (end - start).toString()))
            if (!options.flag("preserveMetadata", true)) addAll(listOf("-map_metadata", "-1", "-map_chapters", "-1"))
            (selectedVideo + selectedAudio + selectedSubtitles).forEach { addAll(listOf("-map", "0:${it.index}")) }
            if (selectedVideo.isNotEmpty()) {
                addAll(listOf("-c:v", videoEncoder))
                if (videoEncoder != "copy") {
                    val videoTrack = selectedVideo.first()
                    options.integer("height", 64..2160)?.let { height ->
                        val (width, scaledHeight) = dims(videoTrack, height, options.flag("allowUpscale"))
                        addAll(listOf("-vf", "scale=$width:$scaledHeight"))
                    }
                    options.integer("frameRate", 1..60)?.let { addAll(listOf("-r", it.toString())) }
                    val pixelFormat = options.text("pixelFormat", "yuv420p")!!
                    if (pixelFormat != "yuv420p") unsupported("Select yuv420p for this video encoder.")
                    addAll(listOf("-pix_fmt", pixelFormat, "-threads:v", threads.toString()))
                    val kbps = options.integer("videoBitrateKbps", 64..30_000, 1500)!!
                    addAll(listOf("-b:v", "${kbps}k"))
                    if (videoEncoder == "libopenh264") {
                        val profile = options.text("profile", "constrained_baseline")!!
                        if (profile !in setOf("constrained_baseline", "main", "high")) unsupported("Choose an OpenH264 profile.")
                        addAll(listOf("-profile:v", profile, "-rc_mode", "bitrate"))
                    }
                    if (videoEncoder in setOf("mjpeg", "mpeg4")) options.integer("quality", 2..31)?.let {
                        addAll(listOf("-q:v", it.toString()))
                    }
                }
            }
            if (selectedAudio.isNotEmpty()) {
                addAll(listOf("-c:a", audioEncoder))
                if (audioEncoder != "copy") {
                    options.integer("audioBitrateKbps", 16..640, 128)?.let { addAll(listOf("-b:a", "${it}k")) }
                    options.integer("audioSampleRate", 8000..96000)?.let { addAll(listOf("-ar", it.toString())) }
                    options.integer("audioChannels", 1..6)?.let { addAll(listOf("-ac", it.toString())) }
                }
                options.integer("defaultAudioTrack", 0..31)?.let { selected ->
                    if (selectedAudio.none { it.index == selected }) unsupported("Choose a default from the selected audio tracks.")
                    selectedAudio.forEachIndexed { index, track ->
                        addAll(listOf("-disposition:a:$index", if (track.index == selected) "+default" else "-default"))
                    }
                }
            }
            if (selectedSubtitles.isNotEmpty()) addAll(listOf("-c:s", subtitleEncoder))
            addAll(listOf("-f", container.muxer, File(stage, output).path))
        }
        return Plan(args, output, duration)
    }

    fun thumbnail(options: MediaOptions, metadata: MediaMetadata, input: File, stage: File, threads: Int, sprite: Boolean): Plan {
        val video = metadata.video ?: unsupported("Select a source with a video track.")
        val height = options.integer("height", 48..1080, if (sprite) 90 else 360)!!
        val (width, actualHeight) = dims(video, height, false)
        val columns = options.integer("columns", 1..10, 5)!!
        val seconds = options.decimal("atSeconds", 0.0..86400.0, 0.0)!!
        val output = options.outputName(if (sprite) "sprite.jpg" else "thumbnail.jpg", "jpg")
        val mapping = if (sprite) {
            val duration = metadata.seconds ?: unsupported("A known duration is required for sprite generation.")
            val interval = options.integer("intervalSeconds", 1..3600, 5)!!
            val count = ceil(duration / interval).toInt()
            val rows = (count + columns - 1) / columns
            if (count !in 1..100 || columns.toLong() * width > 4096 || rows.toLong() * actualHeight > 4096)
                unsupported("Choose a longer interval or smaller thumbnail size. A sprite is limited to 100 tiles and 4096 pixels per side.")
            Sprite(interval, count, columns, rows, width, actualHeight, duration, output)
        } else null
        if (mapping == null && metadata.seconds?.let { seconds >= it } == true)
            unsupported("Choose a timestamp before the end of the source.")
        val args = buildList {
            addAll(prefix(input, threads))
            if (mapping == null && seconds > 0) addAll(listOf("-ss", seconds.toString()))
            addAll(listOf("-map", "0:${video.index}"))
            val filters = if (mapping == null) "scale=$width:$actualHeight" else
                "fps=1/${mapping.interval}:start_time=0:round=up,scale=$width:$actualHeight,tile=${mapping.columns}x${mapping.rows}:nb_frames=${mapping.count}"
            addAll(listOf("-vf", filters, "-frames:v", "1", "-c:v", "mjpeg", "-q:v", "3", "-update", "1",
                "-f", "image2", File(stage, output).path))
        }
        return Plan(args, if (mapping == null) output else "DIRECTORY", mapping?.duration, mapping)
    }

    fun verifyEncoder(encoder: String, type: String, encoders: Set<String>) {
        val supported = when (type) {
            "video" -> setOf("copy", "libopenh264", "mpeg4", "mjpeg")
            "audio" -> setOf("copy", "aac", "flac", "pcm_s16le", "pcm_s24le", "ac3", "eac3")
            else -> setOf("copy", "subrip", "webvtt", "ass", "mov_text")
        }
        if (encoder !in supported || encoder != "copy" && encoder !in encoders)
            throw MediaFailure("MEDIA_ENCODER_UNAVAILABLE", "The media runtime does not offer $encoder for this operation.")
    }

    fun prefix(input: File, threads: Int) = listOf(
        "-hide_banner", "-loglevel", "warning", "-nostdin", "-n", "-nostats", "-progress", "pipe:1",
        "-max_alloc", "134217728", "-filter_threads", threads.toString(), "-filter_complex_threads", threads.toString(),
        "-threads", threads.toString(),
    ) + MediaProbe.inputOptions + listOf("-i", input.path)

    fun dims(track: MediaTrack, requestedHeight: Int, allowUpscale: Boolean = false): Pair<Int, Int> {
        val rotated = kotlin.math.abs(track.rotation % 180) == 90
        val height = if (rotated) track.width else track.height
        val width = if (rotated) track.height else track.width
        if (height < 2 || width < 2) unsupported("The source video dimensions are missing.")
        val scaledHeight = (if (allowUpscale) requestedHeight else minOf(requestedHeight, height)) and 1.inv()
        val scaledWidth = ((width.toDouble() * scaledHeight / height).roundToInt() and 1.inv()).coerceAtLeast(2)
        if (scaledHeight > 2160 || scaledWidth > 4096) unsupported("Choose dimensions within 4096 × 2160.")
        return scaledWidth to scaledHeight
    }

    private fun unsupported(message: String): Nothing = throw MediaFailure("MEDIA_FORMAT_UNSUPPORTED", message)
}

internal data class Sprite(val interval: Int, val count: Int, val columns: Int, val rows: Int, val width: Int,
                            val height: Int, val duration: Double, val image: String) {
    fun vtt(): String = buildString {
        append("WEBVTT\n\n")
        for (index in 0 until count) {
            append(timestamp(index * interval * 1000L))
            append(" --> ")
            append(timestamp(minOf((index + 1) * interval * 1000L, ceil(duration * 1000).toLong())))
            append("\n$image#xywh=${index % columns * width},${index / columns * height},$width,$height\n\n")
        }
    }

    private fun timestamp(ms: Long): String = String.format(java.util.Locale.ROOT,
        "%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
