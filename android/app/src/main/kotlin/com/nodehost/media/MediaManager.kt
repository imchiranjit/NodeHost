package com.nodehost.media

import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.nodehost.EventStream
import com.nodehost.RuntimeManager
import com.nodehost.files.ProjectPathResolver
import com.nodehost.monitoring.ProcessTarget
import com.nodehost.toMap
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors

internal class MediaManager(
    private val context: Context,
    root: File,
    private val dao: MediaDao,
    private val runtime: RuntimeManager,
    private val events: EventStream,
    private val projectSource: (String) -> File,
) {
    private val files = MediaFiles(context, root, dao)
    private val capabilities = MediaCapabilities(runtime.media, MediaExecutor(runtime), files.directory("metadata"))
    private val executor = MediaExecutor(runtime)
    private val serving = MediaServing(runtime, files)
    private val workers = Executors.newFixedThreadPool(2)
    private val prefs = context.getSharedPreferences("media_settings", Context.MODE_PRIVATE)
    private val lock = Any()
    private val active = linkedMapOf<String, Active>()
    private val initialized by lazy {
        dao.reconcile(System.currentTimeMillis())
        files.outputs.listFiles()?.forEach { output ->
            if (UUID_PATTERN.matches(output.name) && dao.job(output.name)?.output == null) {
                // A process can die between the atomic directory move and the Room commit.
                runCatching { ProjectPathResolver.deleteTree(output) }
            }
        }
    }

    private class Active(
        @Volatile var row: MediaJobRow,
        val control: MediaControl = MediaControl(),
        @Volatile var progress: Map<String, Any?> = emptyMap(),
    )

    fun count(): Int = synchronized(lock) { active.size }
    fun isServing() = serving.active()

    fun targets(): List<ProcessTarget> = synchronized(lock) {
        active.values.mapNotNull { job ->
            job.control.observed?.let { ProcessTarget(it, "Media · ${job.row.operation}", job.row.state) }
        }
    }

    fun stopAll() {
        synchronized(lock) { active.values.forEach { it.control.cancel() } }
        serving.stop()
    }

    fun importUris(uris: List<Uri>): List<Map<String, Any>> {
        initialized
        if (uris.size > 8 || dao.inputs().size + uris.size > 100)
            throw MediaFailure("MEDIA_INPUT_INVALID", "Import up to eight files at a time and keep at most 100 stored inputs.")
        val imported = mutableListOf<MediaInputRow>()
        try {
            uris.forEach { imported.add(files.import(it, storageLimit())) }
        } catch (error: Exception) {
            imported.forEach { row ->
                File(files.inputs, row.id).delete()
                dao.removeInput(row.id)
            }
            throw error
        }
        events.emit("media.cacheChanged")
        return imported.map(MediaInputRow::wire)
    }

    fun exportName(id: String): String {
        val row = outputRow(id)
        return if (row.output == "DIRECTORY") {
            if (row.operation == "thumbnail.sprite") "sprite.zip" else "streaming-output.zip"
        } else row.output!!
    }

    fun export(id: String, uri: Uri) = files.export(id, outputRow(id).output!!, uri)

    fun request(method: String, parameters: Map<*, *>): Any? {
        initialized
        val options = MediaOptions(parameters)
        return when (method) {
            "runtimeInfo" -> runtime.media.info()
            "runtime.verify" -> capabilities.verified().also { events.emit("media.runtimeChanged", payload = it) }
            "capabilities" -> capabilities.read()
            "inputs.list" -> dao.inputs().map(MediaInputRow::wire)
            "inputs.remove" -> removeInput(id(options, "inputId"), options.flag("confirmed"))
            "jobs.list", "jobs.history" -> dao.jobs().map(::wire)
            "jobs.snapshot" -> wire(jobRow(id(options)))
            "probe.result" -> {
                val row = outputRow(id(options))
                if (row.operation != "probe") fail("MEDIA_OUTPUT_INVALID", "Choose a completed inspection job.")
                val document = MediaFiles.safeFile(File(files.outputs, row.id), listOf("metadata.json"))
                    ?.takeIf { it.length() <= 2 * 1024 * 1024L }
                    ?: fail("MEDIA_OUTPUT_INVALID", "The metadata document is missing.")
                JSONObject(document.readText()).toMap()
            }
            "jobs.cancel" -> cancel(id(options))
            "jobs.retry" -> {
                val previous = jobRow(id(options))
                if (previous.endedAt == null) fail("MEDIA_JOB_BUSY", "Wait for the previous job to finish.")
                submit(previous.operation, JSONObject(previous.request).toMap())
            }
            "outputs.list" -> dao.outputs().map(::wire)
            "outputs.remove" -> removeOutput(id(options), options.flag("confirmed"))
            "cache.info" -> files.cacheInfo() + ("limitBytes" to storageLimit())
            "cache.clear", "cache.remove" -> cleanup(options.text("jobId"), options.flag("confirmed"))
            "settings.get" -> settings()
            "settings.update" -> updateSettings(options)
            "serving.status" -> serving.status()
            "serving.stop" -> serving.stop().let { serving.status() }
            "serving.start" -> startServing(id(options), options)
            "streaming.inspect", "streaming.validate", "hls.inspect", "hls.validate", "dash.inspect", "dash.validate" -> {
                val row = outputRow(id(options))
                val folder = when {
                    method.startsWith("hls.") -> "hls"
                    method.startsWith("dash.") -> "dash"
                    else -> options.text("format", "hls")!!.lowercase(java.util.Locale.ROOT)
                }
                if (folder !in setOf("hls", "dash")) fail("MEDIA_INPUT_INVALID", "Choose HLS or MPEG-DASH.")
                inspect(row, folder)
            }
            "hls.generate" -> submit("streaming.generate", parameters + ("format" to "HLS"))
            "dash.generate" -> submit("streaming.generate", parameters + ("format" to "DASH"))
            in OPERATIONS -> submit(method, parameters)
            else -> fail("MEDIA_INPUT_INVALID", "Unknown media operation.")
        }
    }

    private fun submit(operation: String, parameters: Map<*, *>): Map<String, Any?> {
        val options = MediaOptions(parameters)
        runtime.media.executable(operation == "probe")
        val project = options.text("projectId")?.let { id(options, "projectId") }
        val input = options.text("inputId")?.let { id(options, "inputId") }
        val source = options.text("path", maximum = 4096)
        if (input == null && (project == null || source == null) || input != null && source != null)
            fail("MEDIA_INPUT_INVALID", "Choose an imported input or a file in a project.")
        val request = json(parameters)
        return synchronized(lock) {
            if (active.size >= prefs.getInt("concurrency", 1)) fail("MEDIA_JOB_BUSY", "Wait for an active media job to finish.")
            if (dao.outputCount() >= 100) fail("MEDIA_STORAGE_INSUFFICIENT", "Remove a completed media output before starting a new job.")
            val row = MediaJobRow(UUID.randomUUID().toString(), project, operation, request, "QUEUED", System.currentTimeMillis())
            val job = Active(row)
            dao.insertJob(row)
            active[row.id] = job
            notify(job, "media.jobCreated")
            workers.execute { run(job, options, input, source) }
            mapOf("jobId" to row.id, "state" to "QUEUED")
        }
    }

    private fun json(parameters: Map<*, *>): String {
        var nodes = 0
        fun validated(value: Any?, depth: Int): Any {
            if (++nodes > 256 || depth > 4) fail("MEDIA_INPUT_INVALID", "The media configuration is too large.")
            return when (value) {
                null -> JSONObject.NULL
                is String -> value.takeIf { it.length <= 4096 } ?: fail("MEDIA_INPUT_INVALID", "A media option exceeds the length limit.")
                is Number, is Boolean -> value
                is Map<*, *> -> JSONObject().apply { value.forEach { (key, item) ->
                    if (key !is String || key.length !in 1..80) fail("MEDIA_INPUT_INVALID", "An option name is invalid.")
                    put(key, validated(item, depth + 1))
                } }
                is List<*> -> org.json.JSONArray().apply { value.forEach { put(validated(it, depth + 1)) } }
                else -> fail("MEDIA_INPUT_INVALID", "A media option has an unsupported type.")
            }
        }
        return validated(parameters, 0).toString().also {
            if (it.length > 16_384) fail("MEDIA_INPUT_INVALID", "The media configuration exceeds the supported size.")
        }
    }

    private fun run(job: Active, options: MediaOptions, inputId: String?, path: String?) {
        val row = job.row
        var scratch: File? = null
        var published: File? = null
        try {
            set(job, row.copy(state = "VALIDATING", startedAt = System.currentTimeMillis()), "media.jobStarted")
            val storageLimit = storageLimit()
            val timeout = options.integer("timeoutSeconds", 5..1800, prefs.getInt("timeoutSeconds", 900))!! * 1000L
            val shutdown = prefs.getInt("shutdownMs", 1500)
            val threads = prefs.getInt("threads", 2)
            options.flag("keepPartial")
            val started = SystemClock.elapsedRealtime()
            val thermal = context.getSystemService(PowerManager::class.java)
            var warnedThermal = false
            val battery = context.getSystemService(BatteryManager::class.java)
            if (battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 0..15 && !battery.isCharging)
                events.emit("media.resourceWarning", row.projectId, payload = mapOf("jobId" to row.id, "reason" to "BATTERY_LOW"))
            fun guard() {
                job.control.check()
                files.guard(storageLimit)
                if (SystemClock.elapsedRealtime() - started > timeout) fail("MEDIA_JOB_TIMEOUT", "The job exceeded its time limit.")
                if (thermal.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                    if (!warnedThermal) {
                        warnedThermal = true
                        events.emit("media.resourceWarning", row.projectId, payload = mapOf("jobId" to row.id, "reason" to "THERMAL_SEVERE"))
                    }
                    if (prefs.getBoolean("stopOnSevereThermal", false))
                        fail("MEDIA_RESOURCE_POLICY", "Android reported severe thermal conditions. Wait for the device to cool.")
                }
            }
            val work = Files.createTempDirectory(files.staging.toPath(), "${row.id}-").toFile()
            scratch = work
            val staged = File(work, "result").apply { check(mkdir()) }
            step(job, "PREPARING_INPUT")
            guard()
            val input = if (inputId != null) files.input(inputId) else {
                val target = File(work, "input.media")
                files.stageSource(projectSource(requireNotNull(row.projectId)), requireNotNull(path), target, storageLimit, job.control)
                target
            }
            step(job, "PROBING")
            fun probe(file: File) = MediaProbe.read({ probe, args ->
                executor.run(work, probe, args, job.control, minOf(timeout, 25_000), shutdown, row.id, row.projectId, guard = ::guard)
            }, file)
            val metadata = probe(input)
            metadata.document.optJSONObject("format")?.put("filename", inputId?.let { dao.input(it)?.name } ?: path?.substringAfterLast('/'))
            val output = if (row.operation == "probe") {
                File(staged, "metadata.json").writeText(metadata.document.toString(2))
                "metadata.json"
            } else {
                step(job, "PROCESSING")
                @Suppress("UNCHECKED_CAST")
                val encoders = (capabilities.read()["encoders"] as? List<String>).orEmpty().toSet()
                fun execute(type: String, args: List<String>, duration: Double?, phase: Int = 0, phases: Int = 1) {
                    val parser = Progress(duration, phase, phases) { update ->
                        job.progress = update
                        notify(job, "media.jobProgress")
                    }
                    val result = executor.run(work, false, args, job.control, timeout, shutdown, row.id, row.projectId,
                        row.operation == "streaming.generate", ::guard, parser::accept)
                    if (result.exitCode != 0) {
                        val code = when (type) {
                            "HLS" -> "HLS_GENERATION_FAILED"
                            "DASH" -> "DASH_GENERATION_FAILED"
                            else -> "MEDIA_TRANSCODING_FAILED"
                        }
                        val diagnostic = when {
                            "not currently supported in container" in result.stderr -> "The selected container does not support a mapped stream."
                            "encoder" in result.stderr.lowercase(java.util.Locale.ROOT) -> "The encoder could not initialize. Check the codec, dimensions and encoder settings."
                            else -> "FFmpeg could not complete this operation. Check the input and selected output settings."
                        }
                        throw MediaFailure(code, diagnostic, result.exitCode)
                    }
                }
                if (row.operation == "streaming.generate") {
                    val configuration = AdaptiveStreaming(options, metadata)
                    val manifests = configuration.generate(input, staged, threads, encoders) { type, args, phase, phases ->
                        execute(type, args, metadata.seconds, phase, phases)
                    }
                    if (options.flag("generateThumbnails")) {
                        val sprite = MediaOperations.thumbnail(options, metadata, input, staged, threads, true)
                        execute("THUMBNAIL", sprite.arguments, sprite.duration)
                        writeSprite(staged, checkNotNull(sprite.sprite))
                    }
                    step(job, "FINALIZING")
                    manifests.forEach { manifest ->
                        val details = mapOf("jobId" to row.id, "format" to manifest.parentFile!!.name, "manifest" to manifest.name)
                        events.emit("streaming.manifestGenerated", row.projectId, payload = details)
                        try {
                            StreamingManifest.inspect(manifest.parentFile!!, manifest.name)
                            events.emit("streaming.outputValidated", row.projectId, payload = details)
                        } catch (error: MediaFailure) {
                            events.emit("streaming.validationFailed", row.projectId, payload = details + ("errorCode" to error.code))
                            throw error
                        }
                    }
                    "DIRECTORY"
                } else {
                    val plan = if (row.operation.startsWith("thumbnail.")) {
                        MediaOperations.thumbnail(options, metadata, input, staged, threads, row.operation == "thumbnail.sprite")
                    } else MediaOperations.convert(row.operation, options, metadata, input, staged, encoders, threads)
                    execute(row.operation, plan.arguments, plan.duration)
                    step(job, "FINALIZING")
                    if (plan.sprite != null) writeSprite(staged, plan.sprite)
                    else {
                        val result = MediaFiles.safeFile(staged, listOf(plan.output))
                        if (result == null || result.length() <= 0) fail("MEDIA_OUTPUT_INVALID", "The output is empty.")
                        if (!row.operation.startsWith("thumbnail.")) probe(result)
                    }
                    plan.output
                }
            }
            guard()
            synchronized(lock) {
                job.control.check()
                published = files.publish(row.id, staged)
                set(job, job.row.copy(state = "COMPLETED", output = output, endedAt = System.currentTimeMillis(), exitCode = 0),
                    "media.jobCompleted")
                published = null
            }
        } catch (error: Exception) {
            published?.let { runCatching { ProjectPathResolver.deleteTree(it) } }
            val failure = when {
                job.control.cancelled -> MediaFailure("MEDIA_JOB_CANCELLED", "The media job was cancelled.")
                error is MediaFailure -> error
                else -> MediaFailure("MEDIA_OUTPUT_INVALID", "The media job could not read or write its selected files.")
            }
            val cancelled = failure.code == "MEDIA_JOB_CANCELLED"
            if (failure.code == "MEDIA_STORAGE_INSUFFICIENT")
                events.emit("media.resourceWarning", row.projectId, payload = mapOf("jobId" to row.id, "reason" to "LOW_STORAGE"))
            if (runCatching { options.flag("keepPartial") }.getOrDefault(false)) {
                val result = scratch?.let { File(it, "result") }
                if (result?.list()?.isNotEmpty() == true) runCatching {
                    Files.move(result.toPath(), File(files.staging, "${row.id}-partial").toPath())
                }
            }
            synchronized(lock) {
                set(job, job.row.copy(state = if (cancelled) "CANCELLED" else "FAILED", endedAt = System.currentTimeMillis(),
                    exitCode = failure.exitCode, errorCode = failure.code, message = failure.message),
                    if (cancelled) "media.jobCancelled" else "media.jobFailed")
            }
        } finally {
            scratch?.let { runCatching { ProjectPathResolver.deleteTree(it) } }
            synchronized(lock) { active.remove(row.id) }
            dao.prune()
            events.emit("media.cacheChanged", row.projectId)
        }
    }

    private fun writeSprite(staged: File, sprite: Sprite) {
        val image = MediaFiles.safeFile(staged, listOf(sprite.image))
            ?: fail("MEDIA_OUTPUT_INVALID", "The sprite image is missing.")
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(image.path, bounds)
        if (bounds.outWidth != sprite.width * sprite.columns || bounds.outHeight != sprite.height * sprite.rows)
            fail("MEDIA_OUTPUT_INVALID", "The sprite image dimensions do not match the VTT layout.")
        File(staged, "sprite.vtt").writeText(sprite.vtt())
    }

    private fun set(job: Active, row: MediaJobRow, event: String? = null) {
        dao.updateJob(row)
        job.row = row
        if (event != null) notify(job, event)
    }

    private fun step(job: Active, state: String) = synchronized(lock) {
        job.control.check()
        set(job, job.row.copy(state = state))
    }

    private fun cancel(id: String): Map<String, Any?> = synchronized(lock) {
        val job = active[id] ?: return@synchronized wire(jobRow(id))
        if (job.row.endedAt == null) {
            job.control.cancel()
            set(job, job.row.copy(state = "CANCELLING"), "media.jobProgress")
        }
        wire(job.row)
    }

    private fun notify(job: Active, type: String) {
        events.emit(type, job.row.projectId, job.control.observed?.generation, wire(job.row, job))
    }

    private fun wire(row: MediaJobRow, current: Active? = synchronized(lock) { active[row.id] }): Map<String, Any?> =
        mapOf("jobId" to row.id, "projectId" to row.projectId, "operation" to row.operation, "state" to row.state,
            "createdAt" to row.createdAt, "startedAt" to row.startedAt, "endedAt" to row.endedAt, "exitCode" to row.exitCode,
            "errorCode" to row.errorCode, "message" to row.message, "output" to row.output, "progress" to current?.progress,
            "pid" to current?.control?.observed?.identity?.child?.pid,
            "generation" to current?.control?.observed?.generation,
            "formats" to if (row.operation == "streaming.generate" && row.output != null)
                listOf("hls", "dash").filter { File(files.outputs, "${row.id}/$it").isDirectory }
                    .map { it.uppercase(java.util.Locale.ROOT) }
            else emptyList(),
            "partialAvailable" to File(files.staging, "${row.id}-partial").isDirectory)

    private fun inspect(row: MediaJobRow, folder: String): Map<String, Any?> {
        val manifest = manifestName(row, folder)
        return StreamingManifest.inspect(File(files.outputs, "${row.id}/$folder"), manifest)
    }

    private fun manifestName(row: MediaJobRow, folder: String): String {
        if (row.operation != "streaming.generate") fail("MEDIA_OUTPUT_INVALID", "Choose a completed streaming job.")
        val config = JSONObject(row.request)
        return if (folder == "hls") config.optString("hlsManifestName", "master.m3u8")
            else config.optString("dashManifestName", "manifest.mpd")
    }

    private fun startServing(id: String, options: MediaOptions): Map<String, Any?> {
        val row = outputRow(id)
        val lan = options.flag("lan")
        if (lan && !options.flag("confirmed")) fail("MEDIA_INPUT_INVALID", "Confirm LAN access before starting the server.")
        val folder = when (options.text("format", "hls")!!.lowercase(java.util.Locale.ROOT)) {
            "dash" -> "dash"
            "hls" -> "hls"
            else -> fail("MEDIA_INPUT_INVALID", "Choose HLS or DASH.")
        }
        val entry = when (row.operation) {
            "streaming.generate" -> "$folder/${manifestName(row, folder)}"
            "thumbnail.sprite" -> "sprite.vtt"
            "probe" -> fail("MEDIA_OUTPUT_INVALID", "Export metadata directly from the inspector.")
            else -> row.output!!
        }
        val root = File(files.outputs, row.id)
        if (MediaFiles.safeFile(root, entry.split('/')) == null) fail("MEDIA_OUTPUT_INVALID", "The requested output is missing.")
        return serving.start(id, root, entry, lan, options.text("corsOrigin", maximum = 512))
    }

    private fun removeInput(id: String, confirmed: Boolean) = synchronized(lock) {
        if (!confirmed) fail("MEDIA_INPUT_INVALID", "Confirm removing this imported media file.")
        if (active.isNotEmpty()) fail("MEDIA_JOB_BUSY", "Wait for active jobs before removing imported files.")
        Files.deleteIfExists(File(files.inputs, id).toPath())
        dao.removeInput(id)
        events.emit("media.cacheChanged")
    }

    private fun removeOutput(id: String, confirmed: Boolean) {
        if (!confirmed) fail("MEDIA_INPUT_INVALID", "Confirm removing this media output.")
        if (serving.serving(id)) fail("MEDIA_JOB_BUSY", "Stop serving this output before removing it.")
        outputRow(id)
        ProjectPathResolver.deleteTree(File(files.outputs, id))
        dao.clearOutput(id)
        events.emit("media.cacheChanged")
    }

    private fun cleanup(id: String?, confirmed: Boolean) = synchronized(lock) {
        if (!confirmed) fail("MEDIA_INPUT_INVALID", "Confirm removing temporary media files.")
        if (active.isNotEmpty()) fail("MEDIA_JOB_BUSY", "Wait for active media jobs before cleaning staging.")
        if (id != null) {
            ProjectPathResolver.deleteTree(File(files.staging, "${identifier(id)}-partial"))
        } else files.staging.listFiles()?.forEach(ProjectPathResolver::deleteTree)
        events.emit("media.cacheChanged")
    }

    private fun settings() = mapOf("concurrency" to prefs.getInt("concurrency", 1), "threads" to prefs.getInt("threads", 2),
        "storageMiB" to prefs.getInt("storageMiB", 2048), "timeoutSeconds" to prefs.getInt("timeoutSeconds", 900),
        "shutdownMs" to prefs.getInt("shutdownMs", 1500), "stopOnSevereThermal" to prefs.getBoolean("stopOnSevereThermal", false))

    private fun updateSettings(options: MediaOptions): Map<String, Any?> {
        prefs.edit().apply {
            options.integer("concurrency", 1..2)?.let { putInt("concurrency", it) }
            options.integer("threads", 1..8)?.let { putInt("threads", it) }
            options.integer("storageMiB", 128..8192)?.let { putInt("storageMiB", it) }
            options.integer("timeoutSeconds", 5..1800)?.let { putInt("timeoutSeconds", it) }
            options.integer("shutdownMs", 100..5000)?.let { putInt("shutdownMs", it) }
            putBoolean("stopOnSevereThermal", options.flag("stopOnSevereThermal", prefs.getBoolean("stopOnSevereThermal", false)))
        }.apply()
        return settings()
    }

    private fun storageLimit() = prefs.getInt("storageMiB", 2048) * 1024L * 1024
    private fun jobRow(id: String) = dao.job(id) ?: fail("MEDIA_INPUT_INVALID", "The media job was not found.")
    private fun outputRow(id: String) = jobRow(id).takeIf { it.state == "COMPLETED" && it.output != null }
        ?: fail("MEDIA_OUTPUT_INVALID", "This media job has no completed output.")
    private fun id(options: MediaOptions, key: String = "jobId") = identifier(options.text(key).orEmpty())
    private fun identifier(value: String): String = value.takeIf { it.matches(UUID_PATTERN) }
        ?: fail("MEDIA_INPUT_INVALID", "The media identifier is invalid.")

    private class Progress(private val duration: Double?, private val phase: Int, private val phases: Int,
                           private val update: (Map<String, Any?>) -> Unit) {
        private val values = mutableMapOf<String, String>()
        private var next = 0L
        fun accept(line: String) {
            val key = line.substringBefore('=')
            if (key in FIELDS) values[key] = line.substringAfter('=', "")
            if (key != "progress") return
            val now = SystemClock.elapsedRealtime()
            if (now >= next || values[key] == "end") {
                val seconds = values["out_time_us"]?.toLongOrNull()?.takeIf { it >= 0 }?.div(1_000_000.0)
                val speed = values["speed"]?.trim()?.removeSuffix("x")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
                val fraction = duration?.let { total -> seconds?.let { (it / total).coerceIn(0.0, 1.0) } }
                update(mapOf("processedSeconds" to seconds, "expectedSeconds" to duration,
                    "fraction" to fraction?.let { (phase + it) / phases }, "phase" to (phase + 1), "phases" to phases,
                    "speed" to speed, "frame" to values["frame"]?.toLongOrNull(), "fps" to values["fps"]?.toDoubleOrNull(),
                    "bitrate" to values["bitrate"]?.trim()?.takeUnless { it == "N/A" }, "bytes" to values["total_size"]?.toLongOrNull(),
                    "etaSeconds" to if (duration != null && seconds != null && speed != null) ((duration - seconds) / speed).coerceAtLeast(0.0) else null))
                next = now + 400
            }
            values.clear()
        }
    }

    companion object {
        private val UUID_PATTERN = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val FIELDS = setOf("out_time_us", "speed", "frame", "fps", "bitrate", "total_size", "progress")
        val OPERATIONS = setOf("probe", "convert", "remux", "transcode", "trim", "audio.extract", "subtitles.extract",
            "subtitles.convert", "thumbnail.generate", "thumbnail.sprite", "streaming.generate")
        private fun fail(code: String, message: String): Nothing = throw MediaFailure(code, message)
    }
}
