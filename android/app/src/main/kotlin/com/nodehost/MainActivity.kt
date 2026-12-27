package com.nodehost

import android.content.Intent
import com.nodehost.monitoring.MonitoringFailure
import com.nodehost.packages.PackageFailure
import com.nodehost.packages.PackageManager
import com.nodehost.packages.PackageInspection
import com.nodehost.media.MediaFailure
import com.nodehost.media.MediaManager
import com.nodehost.media.StremioCompatibility
import android.app.Activity
import android.net.Uri
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.EventChannel
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    private val manager by lazy { Manager.get(this) }
    private val io = Executors.newSingleThreadExecutor()
    private var stream: EventChannel? = null
    private var streamHandler: EventChannel.StreamHandler? = null
    private val terminalOwner = java.util.UUID.randomUUID().toString()
    private var terminalStream: EventChannel? = null
    private var terminalHandler: EventChannel.StreamHandler? = null
    private var picker: MethodChannel.Result? = null
    private var monitoringExport: Map<*, *>? = null
    private var mediaExport: String? = null
    private var fileSelection: Pair<String, Boolean>? = null
    private data class FileGrant(val project: String, val uri: String, val write: Boolean, val expires: Long)
    private val fileGrants = ArrayDeque<FileGrant>()

    private fun rememberFileGrants(uris: List<String>) {
        val (project, write) = fileSelection ?: return
        val expires = android.os.SystemClock.elapsedRealtime() + 600000
        uris.take(200).forEach { fileGrants.addLast(FileGrant(project, it, write, expires)) }
        while (fileGrants.size > 400) fileGrants.removeFirst()
    }

    private fun hasFileGrant(project: String, value: Any?, write: Boolean): Boolean =
        value is String && fileGrants.any {
            it.uri == value && it.write == write && (it.project == project || write && it.project.isEmpty()) &&
                it.expires > android.os.SystemClock.elapsedRealtime()
        }

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        streamHandler = manager.events.handler()
        stream = EventChannel(engine.dartExecutor.binaryMessenger, "nodehost/events/v1").also {
            it.setStreamHandler(streamHandler)
        }
        terminalHandler = manager.terminalEvents.handler(terminalOwner)
        terminalStream = EventChannel(engine.dartExecutor.binaryMessenger, "nodehost/terminal/events/v1").also {
            it.setStreamHandler(terminalHandler)
        }
        MethodChannel(engine.dartExecutor.binaryMessenger,"nodehost/control/v1").setMethodCallHandler { call, result ->
            if (call.method == "project.pick") {
                if (picker != null) { result.error("BUSY","Picker already open",null); return@setMethodCallHandler }
                picker = result
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "application/zip"; addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                }, 41)
                return@setMethodCallHandler
            }
            val args = call.arguments as? Map<*, *> ?: emptyMap<String,Any>()
            if (call.method.startsWith("compatibility.stremio.")) {
                val method = call.method.removePrefix("compatibility.stremio.")
                respondMedia(result, runCatching { StremioCompatibility.request(method) })
                return@setMethodCallHandler
            }
            if (call.method.startsWith("media.")) {
                val method = call.method.removePrefix("media.")
                when (method) {
                    "inputs.pick" -> {
                        if (picker != null) { result.error("BUSY", "Picker already open", null); return@setMethodCallHandler }
                        picker = result
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }, 45)
                    }
                    "outputs.export" -> {
                        val id = args["jobId"] as? String
                        if (id == null || picker != null) {
                            result.error("MEDIA_INPUT_INVALID", "Choose a completed media job when the picker is closed.", null)
                            return@setMethodCallHandler
                        }
                        picker = result
                        mediaExport = id
                        io.execute {
                            val name = runCatching { manager.media.exportName(id) }
                            runOnUiThread {
                                name.fold({ title ->
                                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                        type = when (title.substringAfterLast('.')) {
                                            "zip" -> "application/zip"
                                            "json" -> "application/json"
                                            else -> "application/octet-stream"
                                        }
                                        addCategory(Intent.CATEGORY_OPENABLE)
                                        putExtra(Intent.EXTRA_TITLE, title)
                                    }, 46)
                                }) { failure ->
                                    picker = null
                                    mediaExport = null
                                    respondMedia(result, Result.failure(failure))
                                }
                            }
                        }
                    }
                    "serving.open" -> {
                        io.execute {
                            val url = manager.media.request("serving.status", emptyMap<String, Any>()) as? Map<*, *>
                            val value = url?.get("url") as? String
                            runOnUiThread {
                                val opened = runCatching {
                                    check(value != null)
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(value)))
                                }.isSuccess
                                if (opened) result.success(true)
                                else result.error("MEDIA_OUTPUT_INVALID", "Start serving the output and install a compatible player.", null)
                            }
                        }
                    }
                    else -> {
                        if (method in MediaManager.OPERATIONS || method in setOf("hls.generate", "dash.generate", "jobs.retry", "serving.start")) {
                            if (runCatching { startForegroundService(Intent(this, HostingService::class.java)) }.isFailure) {
                                result.error("SERVICE", "Android could not start the hosting service.", null)
                                return@setMethodCallHandler
                            }
                        }
                        io.execute { respondMedia(result, runCatching { manager.media.request(method, args) }) }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method.startsWith("git.") || call.method.startsWith("github.")) {
                val method = call.method.removePrefix("git.")
                if (method in setOf("clone", "fetch", "pull", "push", "deploy.execute")) {
                    try { startForegroundService(Intent(this, HostingService::class.java)) }
                    catch (_: Exception) {
                        result.error("SERVICE", "Android could not start the hosting service.", null)
                        return@setMethodCallHandler
                    }
                }
                fun respond(outcome: Result<Any?>) = runOnUiThread {
                    outcome.fold({ value -> result.success(value.takeUnless { it is Unit }) }) { error ->
                        val failure = com.nodehost.git.GitManager.safeError(error)
                        result.error(failure.code, failure.message, failure.exit)
                    }
                }
                manager.work.execute {
                    try { manager.gitCommand(method, args, ::respond) }
                    catch (error: Exception) { respond(Result.failure(error)) }
                }
                return@setMethodCallHandler
            }
            if (call.method.startsWith("terminal.")) {
                val method = call.method.removePrefix("terminal.")
                manager.work.execute {
                    val outcome = runCatching {
                        if (method == "closeProject") {
                            require(args["confirmed"] == true) { "TERMINAL_PERMISSION_DENIED: Confirm closing project terminals." }
                            manager.terminal.closeProject(args["projectId"] as? String ?: "")
                            null
                        } else {
                            if (method == "create") (args["projectId"] as? String)?.let(manager.git::reserveTerminal)
                            manager.terminal.request(method, args, terminalOwner)
                        }
                    }
                    val retain = outcome.isSuccess && method in setOf("create", "settings.update") &&
                        manager.terminal.keepInBackground() && manager.terminal.activeCount() > 0
                    runOnUiThread {
                        if (retain) runCatching {
                            startForegroundService(Intent(this, HostingService::class.java))
                        }.onFailure { manager.terminalEvents.notifyChanged() }
                        outcome.fold({ value -> result.success(value) }) { failure ->
                            val message = failure.message ?: "Terminal operation failed."
                            result.error(errorCode(message, failure), message, null)
                        }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method.startsWith("monitoring.")) {
                val method = call.method.removePrefix("monitoring.")
                if (method == "export") {
                    val format = args["format"]
                    if (picker != null) result.error("BUSY", "A document picker is already open.", null)
                    else if (format != "CSV" && format != "JSON") result.error("INVALID_ARGUMENT", "Choose CSV or JSON.", null)
                    else try {
                        picker = result
                        monitoringExport = args
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = if (format == "CSV") "text/csv" else "application/json"
                            putExtra(Intent.EXTRA_TITLE, if (format == "CSV") "nodehost-metrics.csv" else "nodehost-metrics.json")
                        }, 44)
                    } catch (_: Exception) {
                        picker = null
                        monitoringExport = null
                        result.error("MONITORING_EXPORT_FAILED", "Android Documents could not open.", null)
                    }
                } else requestMonitoring(method, args, result)
                return@setMethodCallHandler
            }
            if (call.method in setOf("files.pick", "files.exportDestination")) {
                if (picker != null) { result.error("FILE_BUSY", "A document picker is already open", null); return@setMethodCallHandler }
                val mode = args["mode"] as? String
                val intent = when {
                    call.method == "files.exportDestination" -> Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        type = if (args["zip"] != false) "application/zip" else "application/octet-stream"
                        addCategory(Intent.CATEGORY_OPENABLE)
                        putExtra(Intent.EXTRA_TITLE, args["name"] as? String ?: "nodehost-source.zip")
                    }
                    mode == "tree" -> Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    else -> Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        type = if (mode == "zip") "application/zip" else "*/*"
                        addCategory(Intent.CATEGORY_OPENABLE)
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, mode == "multiple")
                    }
                }
                try {
                    picker = result
                    fileSelection = (args["projectId"] as? String ?: "") to (call.method == "files.exportDestination")
                    startActivityForResult(intent, if (call.method == "files.pick") 43 else 41)
                } catch (_: Exception) {
                    picker = null
                    fileSelection = null
                    result.error("FILE_OPERATION_FAILED", "Android Documents could not open", null)
                }
                return@setMethodCallHandler
            }
            if (call.method == "files.cancel" || call.method == "files.job") {
                val job = args["jobId"] as? String ?: ""
                result.success(if (call.method == "files.cancel") manager.cancelFileJob(job) else manager.fileJob(job))
                return@setMethodCallHandler
            }
            if (call.method.startsWith("files.") || call.method.startsWith("editor.") || call.method == "project.export") {
                val selectedProject = (args["projectId"] ?: args["id"]) as? String ?: ""
                val authorized = when (call.method) {
                    "files.import" -> (args["uris"] as? List<*>)?.let { it.isNotEmpty() && it.all { uri -> hasFileGrant(selectedProject, uri, false) } } == true
                    "files.export", "project.export" -> hasFileGrant(selectedProject, args["uri"], true)
                    else -> true
                }
                if (!authorized) {
                    result.error("FILE_PERMISSION_DENIED", "Choose the source or destination again through Android Documents.", null)
                    return@setMethodCallHandler
                }
                manager.work.execute {
                    try {
                        val legacy = call.method == "project.export"
                        manager.fileCommand(if (legacy) "files.export" else call.method,
                            selectedProject,
                            if (legacy) args + ("paths" to listOf("")) else args) { outcome ->
                            runOnUiThread {
                                outcome.fold({ value ->
                                    if (value is Uri && call.method == "files.share") {
                                        try {
                                            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                                type = contentResolver.getType(value) ?: "application/octet-stream"
                                                putExtra(Intent.EXTRA_STREAM, value)
                                                clipData = android.content.ClipData.newRawUri("NodeHost file", value)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }, null))
                                            result.success(null)
                                        } catch (_: Exception) {
                                            result.error("FILE_OPERATION_FAILED", "No application can share this file", null)
                                        }
                                    } else result.success(value.takeUnless { it is Unit })
                                }) { error ->
                                    val code = if (error is Exception) manager.fileError(error) else "FILE_OPERATION_FAILED"
                                    result.error(code, if (error is android.system.ErrnoException) android.system.Os.strerror(error.errno)
                                        else error.message ?: "File operation failed", null)
                                }
                            }
                        }
                    } catch (error: Exception) {
                        val message = error.message ?: "File operation failed"
                        val code = if (error is com.nodehost.files.FileFailure) manager.fileError(error)
                            else errorCode(message, error)
                        runOnUiThread { result.error(code, message, null) }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method == "environment.pickFile") {
                if (picker != null) { result.error("BUSY", "Picker already open", null); return@setMethodCallHandler }
                picker = result
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }, 41)
                return@setMethodCallHandler
            }
            if (call.method == "project.exportDestination" || call.method == "text.exportDestination") {
                if (picker != null) { result.error("BUSY","Picker already open",null); return@setMethodCallHandler }
                picker = result
                if (call.method == "project.exportDestination") fileSelection = (args["id"] as? String ?: "") to true
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    val zip = call.method == "project.exportDestination"
                    type = if (zip) "application/zip" else "text/plain"
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_TITLE, if (zip) "nodehost-project.zip" else args["name"] as? String ?: "nodehost.txt")
                }, 41)
                return@setMethodCallHandler
            }
            if (call.method == "text.write") {
                io.execute {
                    try {
                        val text = args["text"] as? String ?: ""
                        val uri = Uri.parse(args["uri"] as? String ?: "")
                        require(text.length <= 1048576 && uri.scheme == "content") { "Invalid text export" }
                        requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(text.toByteArray()) }
                        runOnUiThread { result.success(null) }
                    } catch (error: Exception) {
                        runOnUiThread { result.error("EXPORT_FAILED", error.message, null) }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method == "settings.battery") {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    result.success(null)
                } catch (_: Exception) {
                    result.error("UNAVAILABLE", "This device has no battery optimization settings screen", null)
                }
                return@setMethodCallHandler
            }
            if (call.method == "settings.notifications") {
                if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 42)
                result.success(null)
                return@setMethodCallHandler
            }
            if (call.method == "project.inspect" || call.method == "project.discard") {
                io.execute {
                    val job = java.util.UUID.randomUUID().toString()
                    manager.events.emit("job.progress", payload = mapOf("jobId" to job, "state" to "RUNNING", "action" to call.method))
                    try {
                        val value = if (call.method == "project.inspect") manager.inspect(args["uri"].toString())
                            else manager.discard(args["inspectionId"].toString())
                        manager.events.emit("job.finished", payload = mapOf("jobId" to job, "status" to "SUCCEEDED"))
                        runOnUiThread { result.success(value.takeUnless { it is Unit }) }
                    } catch (error: Exception) {
                        manager.events.emit("job.finished", payload = mapOf("jobId" to job, "status" to "FAILED"))
                        runOnUiThread { result.error("IMPORT_FAILED", error.message ?: "Could not read ZIP", null) }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method.startsWith("packages.")) {
                val method = call.method.removePrefix("packages.")
                if (method == "openLink") {
                    val url = PackageInspection.safeLink(args["url"] as? String)
                    if (url == null || args["confirmed"] != true) result.error("INVALID_ARGUMENT", "Choose an HTTPS link to open.", null)
                    else try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        result.success(null)
                    } catch (_: Exception) {
                        result.error("UNAVAILABLE", "No browser could open this link.", null)
                    }
                    return@setMethodCallHandler
                }
                if (method in PackageManager.actions) {
                    try { startForegroundService(Intent(this, HostingService::class.java)) }
                    catch (_: Exception) {
                        result.error("SERVICE", "Android could not start the hosting service.", null)
                        return@setMethodCallHandler
                    }
                }
                fun respond(outcome: Result<Any?>) = runOnUiThread {
                    outcome.fold(result::success) { error ->
                        val failure = error as? PackageFailure
                        val message = failure?.message ?: "The package request could not be completed."
                        result.error(failure?.code ?: "PACKAGE_OPERATION_FAILED", message, null)
                    }
                }
                manager.work.execute {
                    try {
                        manager.packageCommand(method, args["projectId"] as? String ?: "", args, ::respond)
                    } catch (error: Exception) {
                        respond(Result.failure(error))
                    }
                }
                return@setMethodCallHandler
            }
            val id = args["id"] as? String ?: ""
            if (call.method in setOf("server.start", "server.restart", "server.startAll", "server.restartAll", "server.restoreBoot",
                "deps.install", "tunnel.start", "tunnel.restart")) {
                try { startForegroundService(Intent(this,HostingService::class.java)) }
                catch(e: Exception) { result.error("SERVICE",e.message,null); return@setMethodCallHandler }
            }
            manager.work.execute {
                try {
                    val value: Any? = when (call.method) {
                        "runtime.info" -> manager.info()
                        "runtime.verify", "runtime.repair" -> {
                            manager.verifyRuntime(call.method == "runtime.repair") { outcome ->
                                runOnUiThread {
                                    outcome.fold(result::success) { error ->
                                        val message = error.message ?: "Runtime verification failed"
                                        result.error(errorCode(message), message, null)
                                    }
                                }
                            }
                            return@execute
                        }
                        "settings.get" -> manager.settings.read().snapshot() +
                            ("ignoringBatteryOptimizations" to getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
                        "settings.update" -> manager.settings.update(args)
                        "project.commit" -> manager.commit(args["inspectionId"] as? String ?: "",
                            requireNotNull(args["config"] as? Map<*, *>) { "INVALID_ARGUMENT: Supply the project configuration" })
                        "project.list", "server.snapshot" -> manager.list()
                        "project.update", "server.configure" -> {
                            val config = if ("config" in args) requireNotNull(args["config"] as? Map<*, *>) {
                                "INVALID_ARGUMENT: Expected a configuration map"
                            } else args
                            manager.update(id, config)
                        }
                        "project.delete" -> manager.remove(id)
                        "server.start" -> { manager.start(id); mapOf("accepted" to true, "id" to id) }
                        "server.stop" -> { manager.stop(id); mapOf("accepted" to true, "id" to id) }
                        "server.restart" -> { manager.stop(id, true); mapOf("accepted" to true, "id" to id) }
                        "server.startAll", "server.stopAll", "server.restartAll", "server.restoreBoot" -> {
                            val action = when (call.method) {
                                "server.startAll" -> BulkOperations.Action.START
                                "server.stopAll" -> BulkOperations.Action.STOP
                                "server.restartAll" -> BulkOperations.Action.RESTART
                                else -> BulkOperations.Action.RESTORE
                            }
                            val selection = if ("ids" in args) {
                                requireNotNull(args["ids"] as? List<*>) { "INVALID_ARGUMENT: Expected a list of project IDs" }
                                    .map { requireNotNull(it as? String) { "INVALID_ARGUMENT: Expected a project ID" } }
                            } else null
                            manager.startBulk(action, selection)
                        }
                        "job.get" -> manager.bulkStatus(args["jobId"] as? String ?: "")
                        "server.getHealth" -> manager.getHealth(id)
                        "server.checkHealth" -> manager.checkHealth(id)
                        "server.getHistory" -> manager.getHistory(id, (args["limit"] as? Number)?.toInt() ?: 100)
                        "server.clearHistory" -> {
                            require(args["confirmed"] == true) { "CONFIRMATION_REQUIRED: Confirm history removal" }
                            manager.clearHistory(id, (args["before"] as? Number)?.toLong() ?: Long.MAX_VALUE)
                        }
                        "environment.listProfiles", "environment.createProfile", "environment.updateProfile",
                        "environment.deleteProfile", "environment.setActiveProfile", "environment.setVariable",
                        "environment.deleteVariable", "environment.revealVariable", "environment.import",
                        "environment.export" -> {
                            val fromFile = if (call.method == "environment.import" && args["uri"] is String) {
                                val uri = Uri.parse(args["uri"] as String)
                                require(uri.scheme == "content") { "INVALID_ARGUMENT: Select a file through Android Documents" }
                                val data = requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                                    val buffer = ByteArray(262145)
                                    var length = 0
                                    while (length < buffer.size) {
                                        val count = input.read(buffer, length, buffer.size - length)
                                        if (count < 0) break
                                        length += count
                                    }
                                    require(length < buffer.size) { "INVALID_CONFIG: Environment file is too large" }
                                    String(buffer, 0, length, Charsets.UTF_8)
                                }
                                args + ("text" to data)
                            } else args
                            manager.environment.command(call.method.substringAfter('.'), id, fromFile)
                        }
                        "environment.copyVariable" -> {
                            val value = manager.environment.command("revealVariable", id, args) as String
                            runOnUiThread {
                                val clip = android.content.ClipData.newPlainText("NodeHost secret", value)
                                clip.description.extras = android.os.PersistableBundle().apply {
                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                }
                                getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
                                result.success(null)
                            }
                            return@execute
                        }
                        "deps.getStatus", "deps.verify" -> manager.dependencyStatus(id)
                        "deps.install" -> mapOf("jobId" to manager.install(id), "status" to "INSTALLING")
                        "deps.cancel", "job.cancel" -> manager.cancelInstall(id, args["jobId"] as? String)
                        "logs.read", "logs.search", "logs.export" -> manager.readLogs(id,
                            args["query"] as? String ?: "", args["stream"] as? String, args["runId"] as? String,
                            export = call.method == "logs.export")
                        "logs.clear" -> {
                            require(args["confirmed"] == true) { "CONFIRMATION_REQUIRED: Confirm log removal" }
                            manager.clearLogs(id)
                        }
                        "tunnel.runtimeInfo" -> manager.tunnels.runtimeInfo()
                        "tunnel.configure" -> manager.tunnels.configure(id, args)
                        "tunnel.start" -> { manager.allowTunnelChange(id); manager.tunnels.start(id, args["confirmed"] == true) }
                        "tunnel.stop" -> { manager.tunnels.snapshot(id); manager.tunnels.stop(id) }
                        "tunnel.restart" -> { manager.allowTunnelChange(id); manager.tunnels.restart(id, args["confirmed"] == true) }
                        "tunnel.stopAll" -> manager.tunnels.stopAll()
                        "tunnel.snapshot" -> manager.tunnels.snapshot(id)
                        "tunnel.list" -> manager.list().map { manager.tunnels.snapshot(it.getValue("id") as String) }
                        "tunnel.logs.read" -> manager.tunnels.readLogs(id)
                        "tunnel.remove" -> manager.tunnels.remove(id)
                        "tunnel.open", "tunnel.share" -> {
                            val url = requireNotNull(manager.tunnels.snapshot(id)["publicUrl"] as? String) {
                                "Tunnel URL is no longer available."
                            }
                            runOnUiThread {
                                try {
                                    val intent = if (call.method == "tunnel.open") {
                                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                    } else {
                                        Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, url)
                                        }, null)
                                    }
                                    startActivity(intent)
                                    result.success(null)
                                } catch (e: Exception) {
                                    result.error("NODEHOST", "No app could handle the tunnel URL.", null)
                                }
                            }
                            return@execute
                        }
                        else -> { runOnUiThread { result.notImplemented() }; return@execute }
                    }
                    runOnUiThread { result.success(if (value is Unit) null else value) }
                } catch(e: Exception) {
                    val message = e.message ?: "Operation failed"
                    runOnUiThread { result.error(errorCode(message, e), message, null) }
                }
            }
        }
    }
    private fun requestMonitoring(method: String, args: Map<*, *>, result: MethodChannel.Result) {
        manager.monitoring.request(method, args) { outcome ->
            runOnUiThread {
                outcome.fold(result::success) { error ->
                    val failure = error as? MonitoringFailure
                    val invalid = error is IllegalArgumentException
                    result.error(failure?.code ?: if (invalid) "INVALID_ARGUMENT" else "MONITORING_UNAVAILABLE",
                        failure?.message ?: if (invalid) "Check the monitoring request." else "Monitoring could not complete this request.", null)
                }
            }
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        terminalHandler?.onCancel(null)
        terminalStream?.setStreamHandler(null)
        terminalHandler = null
        terminalStream = null
        manager.work.execute { manager.terminal.detach(terminalOwner) }
        streamHandler?.onCancel(null)
        stream?.setStreamHandler(null)
        streamHandler = null
        stream = null
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "nodehost/control/v1").setMethodCallHandler(null)
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun errorCode(message: String, error: Throwable? = null): String {
        val prefix = message.substringBefore(':')
        return if (prefix.matches(Regex("[A-Z][A-Z0-9_]{2,40}"))) prefix
            else if (error is IllegalArgumentException) "INVALID_ARGUMENT" else "NODEHOST"
    }

    private fun respondMedia(result: MethodChannel.Result, outcome: Result<Any?>) = runOnUiThread {
        outcome.fold({ result.success(it.takeUnless { value -> value is Unit }) }) { failure ->
            if (failure is MediaFailure) result.error(failure.code, failure.message, failure.exitCode)
            else result.error("MEDIA_INPUT_INVALID", "The media request could not be completed. Check the file and its Android Documents permissions.", null)
        }
    }
    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == 45 || requestCode == 46) {
            val result = picker ?: return
            picker = null
            val output = mediaExport
            mediaExport = null
            if (resultCode != Activity.RESULT_OK) {
                result.success(null)
                return
            }
            if (requestCode == 45) {
                val uris = data?.clipData?.let { clip ->
                    (0 until minOf(clip.itemCount, 9)).mapNotNull { clip.getItemAt(it).uri }
                } ?: listOfNotNull(data?.data)
                io.execute { respondMedia(result, runCatching { manager.media.importUris(uris) }) }
            } else {
                val uri = data?.data
                io.execute { respondMedia(result, runCatching { manager.media.export(requireNotNull(output), requireNotNull(uri)); true }) }
            }
            return
        }
        if (requestCode == 44) {
            val result = picker
            val args = monitoringExport
            picker = null
            monitoringExport = null
            val uri = data?.data?.takeIf { resultCode == Activity.RESULT_OK }
            if (result != null && args != null && uri != null && uri.scheme == "content")
                requestMonitoring("export", args + ("uri" to uri.toString()), result)
            else result?.success(null)
            return
        }
        if (requestCode == 43) {
            val uris = if (resultCode == Activity.RESULT_OK) {
                data?.clipData?.let { clip -> (0 until clip.itemCount).map { clip.getItemAt(it).uri.toString() } }
                    ?: listOfNotNull(data?.data?.toString())
            } else emptyList()
            rememberFileGrants(uris)
            picker?.success(uris)
            picker = null
            fileSelection = null
        }
        if (requestCode == 41) {
            val uri = if (resultCode == Activity.RESULT_OK) data?.data?.toString() else null
            if (uri != null) rememberFileGrants(listOf(uri))
            picker?.success(uri)
            picker = null
            fileSelection = null
        }
    }
}
