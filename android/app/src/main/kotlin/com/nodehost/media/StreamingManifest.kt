package com.nodehost.media

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

internal object StreamingManifest {
    private const val MAX_MANIFEST = 512 * 1024L
    private const val MAX_SEGMENTS = 12_000
    private val relativeName = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,159}")
    private val attribute = Regex("([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]+))")

    fun inspect(root: File, name: String): Map<String, Any?> {
        val dash = name.endsWith(".mpd", ignoreCase = true)
        val code = if (dash) "DASH_MANIFEST_INVALID" else "HLS_MANIFEST_INVALID"
        if (!dash && !name.endsWith(".m3u8", ignoreCase = true)) invalid(code, "Choose an HLS playlist or DASH MPD.")
        return try {
            val manifest = reference(root, name, code)
            if (dash) inspectDash(root, manifest) else inspectHls(root, manifest)
        } catch (failure: MediaFailure) {
            throw failure
        } catch (failure: Exception) {
            invalid(code, "The manifest could not be parsed (${failure.javaClass.simpleName}).")
        }
    }

    private fun inspectHls(root: File, master: File): Map<String, Any?> {
        val code = "HLS_MANIFEST_INVALID"
        val playlists = linkedMapOf<String, Map<String, Any?>>()
        val referenced = linkedSetOf<String>()
        val boundaries = mutableMapOf<String, List<Double>>()
        fun media(file: File): Map<String, Any?> {
            playlists[file.name]?.let { return it }
            val lines = read(file, code).lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (lines.firstOrNull() != "#EXTM3U" || "#EXT-X-ENDLIST" !in lines)
                invalid(code, "The media playlist is missing its VOD end marker.")
            val target = lines.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }
                ?.substringAfter(':')?.toIntOrNull()?.takeIf { it > 0 } ?: invalid(code, "Target segment duration is missing.")
            val segments = mutableListOf<Map<String, Any?>>()
            var duration: Double? = null
            var init: String? = null
            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-MAP:") -> {
                        val uri = attributes(line)["URI"] ?: invalid(code, "An initialization segment has no URI.")
                        reference(root, uri, code)
                        referenced.add(uri)
                        init = uri
                    }
                    line.startsWith("#EXTINF:") -> {
                        if (duration != null) invalid(code, "A segment reference is missing.")
                        duration = line.substringAfter(':').substringBefore(',').toDoubleOrNull()
                            ?.takeIf { it.isFinite() && it > 0 && kotlin.math.round(it) <= target }
                            ?: invalid(code, "A segment duration is invalid.")
                    }
                    line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-BYTERANGE:") ||
                        line.startsWith("#EXT-X-STREAM-INF:") -> invalid(code, "The playlist uses an unsupported segment layout.")
                    line.startsWith('#') && line.contains("URI=") -> invalid(code, "The playlist includes an unsupported URI attribute.")
                    !line.startsWith('#') -> {
                        val length = duration ?: invalid(code, "A segment has no duration.")
                        reference(root, line, code)
                        referenced.add(line)
                        segments.add(mapOf("uri" to line, "seconds" to length, "initialization" to init))
                        duration = null
                    }
                }
                if (referenced.size > MAX_SEGMENTS) invalid(code, "The playlist exceeds the segment limit.")
            }
            if (segments.isEmpty() || duration != null) invalid(code, "The playlist is incomplete.")
            val timeline = segments.runningFold(0.0) { time, segment -> time + segment["seconds"] as Double }
            boundaries[file.name] = timeline
            val seconds = timeline.last()
            return mapOf("name" to file.name, "durationSeconds" to seconds, "targetDurationSeconds" to target,
                "segmentCount" to segments.size, "segments" to segments.take(100)).also { playlists[file.name] = it }
        }

        val lines = read(master, code).lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.firstOrNull() != "#EXTM3U") invalid(code, "The playlist header is missing.")
        val variants = mutableListOf<Map<String, Any?>>()
        val renditions = mutableListOf<Map<String, String>>()
        var variant: Map<String, String>? = null
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF:") }) {
            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-STREAM-INF:") -> {
                        if (variant != null) invalid(code, "A variant playlist is missing.")
                        variant = attributes(line)
                    }
                    line.startsWith("#EXT-X-MEDIA:") -> {
                        val rendition = attributes(line)
                        val uri = rendition["URI"] ?: invalid(code, "An alternate rendition has no playlist.")
                        media(reference(root, uri, code))
                        renditions.add(rendition)
                    }
                    line.startsWith('#') && line.contains("URI=") -> invalid(code, "The master includes an unsupported URI attribute.")
                    !line.startsWith('#') -> {
                        val config = variant ?: invalid(code, "A variant has no stream attributes.")
                        if (config["BANDWIDTH"]?.toLongOrNull()?.takeIf { it > 0 } == null)
                            invalid(code, "A variant is missing valid bandwidth metadata.")
                        val playlist = media(reference(root, line, code))
                        variants.add(mapOf("uri" to line, "attributes" to config, "durationSeconds" to playlist["durationSeconds"]))
                        variant = null
                    }
                }
                if (playlists.size > 16) invalid(code, "The manifest exceeds the rendition limit.")
            }
            if (variant != null || variants.isEmpty()) invalid(code, "The master playlist is incomplete.")
            for (entry in variants) {
                @Suppress("UNCHECKED_CAST")
                val fields = entry["attributes"] as Map<String, String>
                for (type in listOf("AUDIO", "SUBTITLES")) {
                    val group = fields[type] ?: continue
                    if (renditions.none { it["TYPE"] == type && it["GROUP-ID"] == group })
                        invalid(code, "A variant references a missing $type rendition group.")
                }
            }
            val videoDurations = variants.map { it["durationSeconds"] as Double }
            if (videoDurations.max() - videoDurations.min() > 0.25) invalid(code, "Video rendition durations disagree.")
            val timelines = variants.map { boundaries.getValue(it["uri"] as String) }
            if (timelines.drop(1).any { !aligned(timelines.first(), it) })
                invalid(code, "The video rendition segment boundaries are not aligned.")
        } else media(master)
        return mapOf("type" to "HLS", "manifest" to master.name, "valid" to true, "variants" to variants,
            "renditions" to renditions, "playlists" to playlists.values.toList(), "referencedSegments" to referenced.size)
    }

    private fun inspectDash(root: File, manifest: File): Map<String, Any?> {
        val code = "DASH_MANIFEST_INVALID"
        val xml = read(manifest, code)
        if (Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml))
            invalid(code, "DASH manifests may not contain document types or entities.")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }
        val parser = factory.newDocumentBuilder()
        parser.setEntityResolver { _, _ -> throw org.xml.sax.SAXException("External XML data is disabled.") }
        val document = parser.parse(org.xml.sax.InputSource(xml.reader()))
        val mpd = document.documentElement
        if (mpd.localName != "MPD" || mpd.namespaceURI != "urn:mpeg:dash:schema:mpd:2011" ||
            mpd.getAttribute("type") != "static" || mpd.getElementsByTagNameNS("*", "BaseURL").length != 0 ||
            mpd.getElementsByTagNameNS("*", "ContentProtection").length != 0 ||
            mpd.getElementsByTagNameNS("*", "Location").length != 0 ||
            Regex("\\bxlink:href\\s*=").containsMatchIn(xml))
            invalid(code, "Choose a static DASH MPD with local relative segments.")
        val expectedDuration = runCatching { java.time.Duration.parse(mpd.getAttribute("mediaPresentationDuration")).toMillis() / 1000.0 }
            .getOrNull()?.takeIf { it > 0 } ?: invalid(code, "The MPD must declare its VOD duration.")
        var total = 0
        val periods = children(mpd, "Period")
        if (periods.size != 1) invalid(code, "The validator supports one VOD period.")
        val adaptationSets = children(periods.single(), "AdaptationSet").map { set ->
            val timelines = mutableListOf<List<Double>>()
            val adaptations = children(set, "Representation").map { representation ->
                val id = representation.getAttribute("id").takeIf(relativeName::matches) ?: invalid(code, "A representation ID is invalid.")
                val bandwidth = representation.getAttribute("bandwidth").toLongOrNull()?.takeIf { it > 0 }
                    ?: invalid(code, "A representation has no valid bandwidth.")
                if (representation.getAttribute("codecs").isBlank()) invalid(code, "A representation is missing its codec.")
                val template = (children(representation, "SegmentTemplate") + children(set, "SegmentTemplate")).firstOrNull()
                    ?: invalid(code, "A representation has no supported SegmentTemplate.")
                val timeline = children(template, "SegmentTimeline").singleOrNull()
                    ?: invalid(code, "A representation has no SegmentTimeline.")
                val scale = template.getAttribute("timescale").toLongOrNull()?.takeIf { it in 1..1_000_000_000 }
                    ?: invalid(code, "A timescale is invalid.")
                val init = template.getAttribute("initialization").replace("\$RepresentationID\$", id)
                reference(root, init, code)
                val media = template.getAttribute("media").replace("\$RepresentationID\$", id)
                val numberToken = Regex(Regex.escape("\$Number") + "(?:%0([1-9])d)?" + Regex.escape("\$")).find(media)
                val timeToken = "\$Time\$"
                if (numberToken == null && timeToken !in media) invalid(code, "The media segment template is unsupported.")
                var time = 0L
                var first: Long? = null
                var number = template.getAttribute("startNumber").toIntOrNull()?.takeIf { it in 0..1_000_000 } ?: 1
                val samples = mutableListOf<Map<String, Any?>>()
                val boundaries = mutableListOf<Double>()
                val startNumber = number
                for (segment in children(timeline, "S")) {
                    val ticks = segment.getAttribute("d").toLongOrNull()?.takeIf { it in 1..(86400 * scale) }
                        ?: invalid(code, "The timeline contains an invalid segment duration.")
                    val repeat = if (segment.hasAttribute("r")) segment.getAttribute("r").toIntOrNull()?.takeIf { it in 0..MAX_SEGMENTS }
                        ?: invalid(code, "The timeline contains an unbounded repeat.") else 0
                    if (segment.hasAttribute("t")) time = segment.getAttribute("t").toLongOrNull()?.takeIf { it in 0..(86400 * scale) }
                        ?: invalid(code, "The timeline contains an invalid start time.")
                    if (first == null) first = time
                    if (total + repeat + 1 > MAX_SEGMENTS) invalid(code, "The MPD exceeds the segment limit.")
                    repeat(repeat + 1) {
                        val name = if (numberToken == null) media.replace(timeToken, time.toString())
                            else media.replace(numberToken.value, number.toString().padStart(numberToken.groupValues[1].toIntOrNull() ?: 0, '0'))
                        reference(root, name, code)
                        boundaries.add(time / scale.toDouble())
                        if (samples.size < 30) samples.add(mapOf("uri" to name, "start" to time, "duration" to ticks))
                        total++
                        time += ticks
                        number++
                    }
                }
                if (number == startNumber) invalid(code, "The segment timeline is empty.")
                val seconds = (time - (first ?: 0)) / scale.toDouble()
                boundaries.add(time / scale.toDouble())
                timelines.add(boundaries)
                val segmentSeconds = samples.maxOf { (it["duration"] as Long) / scale.toDouble() }
                if (abs(seconds - expectedDuration) > maxOf(0.25, segmentSeconds))
                    invalid(code, "A representation's timeline disagrees with the MPD duration.")
                mapOf("id" to id, "bandwidth" to bandwidth, "codec" to representation.getAttribute("codecs"),
                    "width" to representation.getAttribute("width").toIntOrNull(), "height" to representation.getAttribute("height").toIntOrNull(),
                    "frameRate" to representation.getAttribute("frameRate").ifEmpty { set.getAttribute("frameRate") },
                    "audioChannels" to children(representation, "AudioChannelConfiguration").firstOrNull()?.getAttribute("value"),
                    "timescale" to scale, "mediaTemplate" to template.getAttribute("media"), "initialization" to init,
                    "segmentCount" to (number - startNumber), "durationSeconds" to seconds, "segments" to samples)
            }
            if (adaptations.isEmpty()) invalid(code, "An adaptation set is empty.")
            if (set.getAttribute("contentType") == "video" && timelines.drop(1).any { !aligned(timelines.first(), it) })
                invalid(code, "The video representation segment boundaries are not aligned.")
            mapOf("id" to set.getAttribute("id"), "contentType" to set.getAttribute("contentType"),
                "language" to set.getAttribute("lang"), "representations" to adaptations)
        }
        if (adaptationSets.isEmpty() || total == 0 || adaptationSets.size > 16)
            invalid(code, "The MPD is missing supported adaptation sets.")
        return mapOf("type" to "DASH", "manifest" to manifest.name, "valid" to true, "mpdType" to "static",
            "durationSeconds" to expectedDuration, "periods" to 1, "adaptationSets" to adaptationSets, "referencedSegments" to total)
    }

    private fun children(element: Element, tag: String): List<Element> = buildList {
        val nodes = element.childNodes
        for (index in 0 until nodes.length) {
            val item = nodes.item(index)
            if (item is Element && item.localName == tag && item.namespaceURI == element.namespaceURI) add(item)
        }
    }

    private fun attributes(line: String) = attribute.findAll(line.substringAfter(':')).associate {
        it.groupValues[1] to (it.groups[2]?.value ?: it.groupValues[3])
    }

    private fun aligned(first: List<Double>, other: List<Double>): Boolean =
        first.size == other.size && first.indices.all { abs(first[it] - other[it]) <= 0.05 }

    private fun reference(root: File, name: String, code: String): File {
        if (!relativeName.matches(name)) invalid(code, "A segment or playlist reference must be a local relative filename.")
        return MediaFiles.safeFile(root, listOf(name))?.takeIf { it.length() > 0 }
            ?: invalid("STREAMING_SEGMENT_MISSING", "A referenced playlist, initialization segment or media segment is missing.")
    }

    private fun read(file: File, code: String): String {
        if (file.length() !in 1..MAX_MANIFEST) invalid(code, "The manifest exceeds the supported size.")
        return file.readText()
    }

    private fun invalid(code: String, message: String): Nothing = throw MediaFailure(code, message)
}
