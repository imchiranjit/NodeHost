package com.nodehost

import android.app.Instrumentation
import android.content.ContentValues
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import com.nodehost.media.MediaFailure
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

internal class MediaSmoke(
    instrument: Instrumentation,
    private val manager: Manager,
    private val project: String,
    private val port: Int,
) {
    private val context = instrument.targetContext
    private val root = File(context.filesDir, "nodehost/projects/$project/source")
    private val playback = StreamingPlayback(instrument)
    private val inputName = "media fixture 測試.mkv"
    private val input = mapOf("projectId" to project, "path" to inputName)
    private val jobs = mutableListOf<String>()
    private val report = linkedMapOf<String, Any?>()

    fun run(keepStreamingOutput: Boolean): Map<String, Any?> {
        try {
            val caps = request("capabilities")
            check(caps["available"] == true && "libopenh264" in (caps["encoders"] as List<*>)) { caps }
            check((caps["streamingMuxers"] as List<*>).containsAll(listOf("dash", "hls")))
            check(request("runtime.verify")["ok"] == true)
            timing("fixture") { fixture() }
            documentRoundTrip()
            timing("nodeSubprocess") { nodeSubprocess() }
            val probe = timing("probe") { complete("probe") }
            val metadata = request("probe.result", mapOf("jobId" to probe))
            check((metadata["streams"] as List<*>).size == 4) { metadata }
            timing("remux") { complete("remux", mapOf("container" to "mkv", "includeSubtitles" to true)) }
            timing("transcode") { complete("transcode", mapOf("height" to 120, "videoBitrateKbps" to 290)) }
            timing("audio") { complete("audio.extract", mapOf("container" to "wav", "audioTracks" to listOf(2))) }
            timing("subtitles") { complete("subtitles.extract", mapOf("container" to "vtt")) }
            timing("thumbnail") { complete("thumbnail.generate", mapOf("atSeconds" to 1.0, "height" to 90)) }
            val sprite = timing("sprite") { complete("thumbnail.sprite", mapOf("intervalSeconds" to 2, "columns" to 3)) }
            val spriteUrl = request("serving.start", mapOf("jobId" to sprite))["url"] as String
            check(fetch(spriteUrl).second.contains("#xywh=0,0,"))
            request("serving.stop")

            val ladder = listOf(mapOf("height" to 180, "bitrateKbps" to 600), mapOf("height" to 96, "bitrateKbps" to 160))
            val both = timing("hlsAndDash") {
                complete("streaming.generate", mapOf("videoRepresentations" to ladder, "segmentDurationSeconds" to 2,
                    "audioTracks" to listOf(1, 2), "defaultAudioTrack" to 2))
            }
            val hls = request("hls.validate", mapOf("jobId" to both))
            val dash = request("dash.validate", mapOf("jobId" to both))
            check((hls["variants"] as List<*>).size == 2 && (hls["renditions"] as List<*>).size == 2) { hls }
            val sets = dash["adaptationSets"] as List<*>
            check(sets.size == 3 && ((sets.first() as Map<*, *>)["representations"] as List<*>).size == 2) { dash }
            report["hlsSegments"] = hls["referencedSegments"]
            report["dashSegments"] = dash["referencedSegments"]
            val ts = timing("hlsTsSubtitles") {
                complete("hls.generate", mapOf("container" to "MPEG_TS", "segmentDurationSeconds" to 2,
                    "videoRepresentations" to ladder, "includeSubtitles" to true, "subtitleTracks" to listOf(3)))
            }
            val withText = request("hls.inspect", mapOf("jobId" to ts))
            check((withText["renditions"] as List<*>).filterIsInstance<Map<*, *>>().any { it["TYPE"] == "SUBTITLES" }) { withText }
            val url = request("serving.start", mapOf("jobId" to both))["url"] as String
            check(fetch(url, mime = "application/vnd.apple.mpegurl").second.startsWith("#EXTM3U"))
            check(fetch(url.substringBeforeLast('/') + "/video0-00000.m4s", "bytes=0-31", "video/iso.segment").first == 206)
            check(fetch(url.substringBeforeLast('/') + "/%2E%2E/%2E%2E/databases/nodehost.db").first == 404)
            report["hlsPlayback"] = playback.verify(url, dash = false, expectedAudio = 2)
            report["hlsAutomaticPlayback"] = playback.verifyAutomatic(url, dash = false)
            val mpd = request("serving.start", mapOf("jobId" to both, "format" to "dash"))["url"] as String
            check(fetch(mpd, mime = "application/dash+xml").second.contains("SegmentTimeline"))
            report["dashPlayback"] = playback.verify(mpd, dash = true, expectedAudio = 2)
            report["dashAutomaticPlayback"] = playback.verifyAutomatic(mpd, dash = true)
            val subtitleUrl = request("serving.start", mapOf("jobId" to ts))["url"] as String
            report["hlsSubtitlePlayback"] = playback.verify(subtitleUrl, dash = false, expectedAudio = 1, subtitles = true)
            request("serving.stop")
            val malformed = File(root, "invalid.media").apply { writeText("This input is intentionally invalid.") }
            val bad = start("probe", mapOf("path" to malformed.name))
            check(ended(bad)["errorCode"] == "MEDIA_PROBE_FAILED")
            val heavyLadder = listOf(720, 540, 360, 240).map { height ->
                mapOf("height" to height, "bitrateKbps" to height * 3)
            }
            val cancelled = start("streaming.generate", mapOf("videoRepresentations" to heavyLadder,
                "frameRate" to 30, "allowUpscale" to true, "keepPartial" to true, "segmentDurationSeconds" to 1))
            val expires = SystemClock.elapsedRealtime() + 10_000
            var identity: com.nodehost.monitoring.ProcessIdentity? = null
            while (identity == null && SystemClock.elapsedRealtime() < expires) {
                identity = manager.media.targets().firstOrNull {
                    it.owned.operationId == cancelled && it.owned.role == com.nodehost.monitoring.ProcessRole.MEDIA_STREAMING
                }?.owned?.identity
                if (identity == null) Thread.sleep(20)
            }
            val child = checkNotNull(identity) { "Streaming subprocess identity did not become available" }.child
            val busy = runCatching { start("probe") }.exceptionOrNull() as? MediaFailure
            check(busy?.code == "MEDIA_JOB_BUSY") { "Concurrent job limit did not apply" }
            Thread.sleep(200)
            val before = SystemClock.elapsedRealtime()
            request("jobs.cancel", mapOf("jobId" to cancelled))
            val cancelledRow = ended(cancelled)
            check(cancelledRow["state"] == "CANCELLED") { cancelledRow }
            report["cancelMs"] = SystemClock.elapsedRealtime() - before
            report["cancelledActivePid"] = child.pid
            check(com.nodehost.monitoring.ProcReader.stat(child.pid)?.startTicks != child.startTicks)
            report["keptPartialFiles"] = cancelledRow["partialAvailable"]
            request("cache.remove", mapOf("jobId" to cancelled, "confirmed" to true))
            check(request("jobs.snapshot", mapOf("jobId" to cancelled))["partialAvailable"] == false)
            check(manager.media.targets().isEmpty())
            if (keepStreamingOutput) {
                jobs.remove(both)
                jobs.remove(ts)
                report["streamingJobId"] = both
                report["subtitleJobId"] = ts
            }
            return report
        } finally {
            request("serving.stop")
            jobs.forEach { id ->
                runCatching { request("jobs.cancel", mapOf("jobId" to id)) }
                runCatching { ended(id) }
                runCatching { request("outputs.remove", mapOf("jobId" to id, "confirmed" to true)) }
            }
        }
    }

    private fun fixture() {
        val subtitle = File(root, "fixture.srt").apply { writeText("1\n00:00:00,300 --> 00:00:03,000\nSynthetic caption\n") }
        val command = manager.runtimeManager.media.ffmpeg
        val process = ProcessBuilder(command.path, "-nostdin", "-hide_banner", "-v", "error",
            "-f", "lavfi", "-i", "testsrc2=s=320x180:r=24", "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo",
            "-i", subtitle.path, "-map", "0:v", "-map", "1:a", "-map", "1:a", "-map", "2:s", "-t", "8",
            "-c:v", "libopenh264", "-b:v", "320k", "-g", "48", "-c:a", "aac", "-c:s", "subrip",
            "-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=spa", "-metadata:s:s:0", "language=eng",
            File(root, inputName).path).directory(root).redirectErrorStream(true).start()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "Fixture generation timeout" }
        check(process.exitValue() == 0) { process.inputStream.bufferedReader().readText() }
    }

    private fun documentRoundTrip() {
        val resolver = context.contentResolver
        val sample = UUID.randomUUID().toString()
        fun temporaryDocument(extension: String, mime: String): Uri = checkNotNull(
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "nodehost-media-$sample.$extension")
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }),
        )
        val source = temporaryDocument("mkv", "video/x-matroska")
        var destination: Uri? = null
        var inputId: String? = null
        try {
            checkNotNull(resolver.openOutputStream(source)).use { output ->
                File(root, inputName).inputStream().use { it.copyTo(output) }
            }
            val imported = manager.media.importUris(listOf(source)).single()
            inputId = imported["id"] as String
            check(imported["bytes"] == File(root, inputName).length())
            val id = (request("probe", mapOf("inputId" to inputId))["jobId"] as String).also(jobs::add)
            check(ended(id)["state"] == "COMPLETED")
            destination = temporaryDocument("json", "application/json")
            manager.media.export(id, destination)
            val content = checkNotNull(resolver.openInputStream(destination)).bufferedReader().use { it.readText() }
            check(org.json.JSONObject(content).getJSONArray("streams").length() == 4)
            report["contentUriImportExport"] = true
        } finally {
            inputId?.let { request("inputs.remove", mapOf("inputId" to it, "confirmed" to true)) }
            destination?.let { resolver.delete(it, null, null) }
            resolver.delete(source, null, null)
        }
    }

    private fun nodeSubprocess() {
        File(root, "server.js").writeText(
            """
            const http = require('node:http')
            const {spawn, execFile} = require('node:child_process')
            const results = {}
            function check(key, command, expected) {
              return new Promise((resolve, reject) => {
                const child = spawn(command, ['-version'])
                let stdout = ''
                child.stdout.on('data', data => { stdout += data })
                child.on('error', reject)
                child.on('close', code => { results[key] = code === 0 && stdout.includes(expected); resolve() })
              })
            }
            async function run() {
              await check('spawnAbsolute', process.env.FFMPEG_PATH, 'ffmpeg version 8.0.3')
              await check('spawnPath', 'ffmpeg', 'ffmpeg version 8.0.3')
              await check('spawnProbePath', 'ffprobe', 'ffprobe version 8.0.3')
              await new Promise((resolve, reject) => execFile(process.env.FFPROBE_PATH, ['-version'], (error, stdout) => {
                if (error) return reject(error)
                results.execFile = stdout.includes('ffprobe version 8.0.3'); resolve()
              }))
              const esm = await import('node:child_process')
              results.esm = esm.spawnSync('ffprobe', ['-version']).status === 0
              http.createServer((req,res) => res.end(JSON.stringify(results))).listen(Number(process.env.PORT), process.env.HOST)
            }
            run().catch(err => { console.error(err); process.exitCode = 1 })
            """.trimIndent(),
        )
        task { manager.start(project) }
        try {
            val expiry = SystemClock.elapsedRealtime() + 15_000
            var response: String? = null
            while (SystemClock.elapsedRealtime() < expiry && response == null) {
                response = runCatching { fetch("http://127.0.0.1:$port/").second }.getOrNull()
                if (response == null) Thread.sleep(100)
            }
            check(response != null) { "Managed Node media fixture did not start" }
            val json = org.json.JSONObject(response)
            for (key in listOf("spawnAbsolute", "spawnPath", "spawnProbePath", "execFile", "esm")) check(json.getBoolean(key)) { response }
        } finally {
            task { manager.stop(project) }
        }
    }

    private fun complete(method: String, options: Map<String, Any?> = emptyMap()): String {
        val id = start(method, options)
        val row = ended(id)
        check(row["state"] == "COMPLETED") { "$method: $row" }
        return id
    }

    private fun start(method: String, options: Map<String, Any?> = emptyMap()): String =
        (request(method, input + options)["jobId"] as String).also(jobs::add)

    private fun ended(id: String): Map<*, *> {
        val deadline = SystemClock.elapsedRealtime() + 45_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val row = request("jobs.snapshot", mapOf("jobId" to id))
            if (row["endedAt"] != null && manager.media.targets().isEmpty()) {
                Thread.sleep(80)
                return row
            }
            Thread.sleep(60)
        }
        error("Timed out waiting for media job $id")
    }

    private fun request(method: String, options: Map<String, Any?> = emptyMap()): Map<*, *> =
        manager.media.request(method, options) as? Map<*, *> ?: emptyMap<Any, Any>()

    private fun <T> timing(label: String, action: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        val value = action()
        report["${label}Ms"] = SystemClock.elapsedRealtime() - start
        return value
    }

    private fun <T> task(action: () -> T) = manager.work.submit(Callable { action() }).get(20, TimeUnit.SECONDS)

    private fun fetch(url: String, range: String? = null, mime: String? = null): Pair<Int, String> {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = 1500
            connection.readTimeout = 1500
            if (range != null) connection.setRequestProperty("Range", range)
            val status = connection.responseCode
            if (mime != null) check(connection.contentType == mime) { "Unexpected content type: ${connection.contentType}" }
            val body = if (status in 200..299) connection.inputStream.use { stream ->
                val bytes = ByteArray(512 * 1024)
                val length = stream.readNBytes(bytes, 0, bytes.size)
                bytes.decodeToString(0, length)
            } else ""
            return status to body
        } finally {
            connection.disconnect()
        }
    }
}
