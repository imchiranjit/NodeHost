package com.nodehost.terminal

import android.content.Context
import android.os.SystemClock
import com.nodehost.RuntimeManager
import com.nodehost.files.FileFailure
import com.nodehost.files.ProjectPathResolver
import com.nodehost.monitoring.MonitoredProcess
import com.nodehost.monitoring.ProcessRole
import com.nodehost.monitoring.ProcessTarget
import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CompletableFuture
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/** Registry and transitions live on the hosting supervisor executor. PTY pipes use bounded background work. */
internal class TerminalManager(
    context: Context, base: File, private val work: ScheduledExecutorService, runtime: RuntimeManager,
    private val source: (String) -> File, private val title: (String) -> String,
    private val siteEnvironment: (String) -> Map<String, String>,
    private val profile: (String) -> Pair<String, Map<String, String>>,
    private val canMutate: (String) -> Unit,
    private val fingerprint: (String) -> Map<String, String>,
    private val reconcile: (String, Set<String>) -> Unit,
    private val sourceActivity: (String) -> Unit,
    private val changed: () -> Unit,
) {
    private val backend = TerminalRuntime(context, runtime)
    private val root = File(base, "terminal")
    private val home = File(root, "home")
    private val temporary = File(context.cacheDir.canonicalFile, "nodehost-terminal")
    private val prefs = TerminalPreferences(context, File(root, "transcripts"))
    private val io = Executors.newFixedThreadPool(19)
    private val pathChanges = mutableMapOf<String, Map<String, String>>()
    private val pendingSourceEvents = mutableSetOf<String>()
    private var lastCheck = 0L
    private var pendingCheck = false
    private val sessionHistory = mutableMapOf<String, MutableList<String>>()
    private val sessions = linkedMapOf<String, TerminalSession>()
    private var loaded = false
    private var generation = System.currentTimeMillis() * 1000

    fun request(method: String, args: Map<*, *>, owner: String): Any? {
        loadRecent()
        return when (method) {
            "runtimeInfo" -> backend.info()
            "settings.get" -> prefs.settings() + ("lastSessionId" to prefs.last())
            "settings.update", "history.configure" -> prefs.update(args).also {
                if (it["historyMode"] == "off") sessionHistory.clear()
            }
            "create" -> create(args).snapshot()
            "list" -> sessions.values.toList().asReversed().map { it.snapshot() }
            "closeAll" -> { closeAll(); null }
            "history.list", "history.clear", "history.remember" -> history(method, args)
            else -> {
                val session = find(args)
                when (method) {
                    "snapshot" -> session.snapshot()
                    "attach" -> {
                        session.attachment = owner
                        if (prefs.settings()["restoreLast"] == true) prefs.viewed(session.id)
                        session.snapshot()
                    }
                    "detach" -> { if (session.attachment == owner) session.attachment = null; null }
                    "write" -> {
                        val bytes = args["bytes"] as? ByteArray
                        require(bytes != null && bytes.size in 1..4096) { "INVALID_ARGUMENT: Send 1 to 4096 terminal bytes." }
                        write(session, bytes)
                        null
                    }
                    "sendSignal" -> {
                        when (args["signal"]) {
                            "SIGINT" -> write(session, byteArrayOf(3))
                            "TERMINATE" -> close(session)
                            else -> error("TERMINAL_OPERATION_UNSUPPORTED: Use terminal control keys or close the session.")
                        }
                        null
                    }
                    "resize" -> {
                        val columns = dimension(args, "columns", session.columns)
                        val rows = dimension(args, "rows", session.rows)
                        if (session.state == TerminalState.RUNNING && (columns != session.columns || rows != session.rows)) {
                            session.queue('R'.code, byteArrayOf((columns shr 8).toByte(), columns.toByte(),
                                (rows shr 8).toByte(), rows.toByte()))
                        }
                        session.snapshot()
                    }
                    "close" -> { close(session); null }
                    "forget" -> {
                        check(!session.active) { "TERMINAL_PERMISSION_DENIED: Close this session before removing it." }
                        forget(session.id)
                        persist()
                        null
                    }
                    "rename" -> { session.title = validTitle(args["title"]); persist(); session.snapshot() }
                    "clearScrollback" -> {
                        session.buffer.clear()
                        transcript(session.id).delete()
                        session.buffer.end()
                    }
                    "getScrollback" -> {
                        val offset = (args["offset"] as? Number)?.toLong() ?: 0L
                        require(offset >= 0)
                        val data = session.buffer.read(offset, 32 * 1024)
                        mapOf("offset" to data.start, "end" to data.end, "dropped" to data.dropped, "bytes" to data.bytes)
                    }
                    else -> error("TERMINAL_OPERATION_UNSUPPORTED: Unknown terminal operation.")
                }
            }
        }
    }

    private fun create(args: Map<*, *>): TerminalSession {
        require(args["confirmed"] == true) { "TERMINAL_PERMISSION_DENIED: Acknowledge trusted local access." }
        val settings = prefs.settings()
        check(activeCount() < (settings.getValue("maxSessions") as Int)) {
            "TERMINAL_SESSION_LIMIT_REACHED: Close a running terminal or increase the limit."
        }
        val type = TerminalType.entries.firstOrNull { it.name == (args["sessionType"] ?: settings["defaultType"]) }
            ?: error("INVALID_ARGUMENT: Choose a supported session type.")
        require(args["projectId"] == null || args["projectId"] is String)
        require(args["workingDirectory"] == null || args["workingDirectory"] is String)
        require(args["loadEnvironmentProfile"] == null || args["loadEnvironmentProfile"] is Boolean)
        require(args["arguments"] == null || args["arguments"] is List<*>)
        val project = args["projectId"] as? String
        require(project != null || type in setOf(TerminalType.GENERAL_SHELL, TerminalType.NODE_REPL)) {
            "INVALID_ARGUMENT: Select a project for this session."
        }
        require(type != TerminalType.GENERAL_SHELL || project == null)
        val relative = (args["workingDirectory"] as? String ?: "").let { if (it == ".") "" else it }
        val directory = if (project == null) {
            require(relative.isEmpty())
            ensureDirectory(home)
        } else resolve(source(project), relative, true)
        val arguments = (args["arguments"] as? List<*>)?.map {
            require(it is String && it.length <= 2048 && '\u0000' !in it)
            it
        }.orEmpty()
        require(arguments.size <= 32 && arguments.sumOf { it.toByteArray().size } <= 16_384)
        require(arguments.isEmpty() || type in setOf(TerminalType.NPM_COMMAND, TerminalType.DIRECT_PROCESS))
        val entry = if (type == TerminalType.DIRECT_PROCESS) {
            val path = args["entrypoint"] as? String ?: error("INVALID_ARGUMENT: Select a JavaScript file.")
            require(path.substringAfterLast('.') in setOf("js", "cjs", "mjs")) { "INVALID_ARGUMENT: Select a JavaScript file." }
            resolve(source(requireNotNull(project)), path, false).path
        } else null
        val mutation = type == TerminalType.NPM_COMMAND && validateNpm(arguments)
        if (mutation) {
            val manifest = File(directory, "package.json")
            require(manifest.isFile && manifest.length() in 1..(1024 * 1024) &&
                !org.json.JSONObject(manifest.readText()).has("workspaces")) {
                    "TERMINAL_OPERATION_UNSUPPORTED: Direct dependency operations require a non-workspace package."
                }
            require(relative.isEmpty()) { "TERMINAL_OPERATION_UNSUPPORTED: Select the project root for package changes." }
            require(args["confirmMutation"] == true) { "TERMINAL_PERMISSION_DENIED: Confirm the npm operation." }
            canMutate(requireNotNull(project))
        }
        val profileData = if (args["loadEnvironmentProfile"] == true) profile(requireNotNull(project)) else null
        val environment = project?.let(siteEnvironment).orEmpty()
        val name = args["title"]?.let(::validTitle) ?: when (type) {
            TerminalType.GENERAL_SHELL -> "Shell"
            TerminalType.NODE_REPL -> "Node REPL"
            TerminalType.NPM_COMMAND -> "npm ${arguments.first()}"
            TerminalType.DIRECT_PROCESS -> requireNotNull(entry).substringAfterLast('/')
            TerminalType.PROJECT_SHELL -> title(requireNotNull(project))
        }
        if (project != null && project !in pathChanges) pathChanges[project] = fingerprint(project)
        val session = TerminalSession(UUID.randomUUID().toString(), ++generation, type, project, directory,
            relative, name, dimension(args, "columns", 80), dimension(args, "rows", 24), profileData?.first,
            mutation, settings["persistOutput"] == true, (settings.getValue("outputKiB") as Int) * 1024)
        sessions[session.id] = session
        session.state = TerminalState.STARTING
        persist()
        io.execute {
            val outcome = runCatching {
                val sessionHome = ensureDirectory(home)
                val tmp = ensureDirectory(File(ensureDirectory(temporary), session.id))
                backend.start(session, sessionHome, tmp, profileData?.second.orEmpty(), entry, arguments, environment)
            }
            work.execute {
                outcome.fold({ process -> started(session, process) }, {
                    val error = when {
                        it is TerminalLaunchCancelled -> null
                        it.message?.startsWith("PTY_RUNTIME_UNAVAILABLE:") == true -> "PTY_RUNTIME_UNAVAILABLE"
                        else -> "PTY_CREATION_FAILED"
                    }
                    finish(session, null, error)
                })
            }
        }
        return session
    }

    private fun validateNpm(args: List<String>): Boolean {
        require(args.isNotEmpty()) { "INVALID_ARGUMENT: Select an npm operation." }
        return when (args[0]) {
            "--version", "ls" -> { require(args.size == 1); false }
            "install", "ci" -> {
                require(args.drop(1).all { it in setOf("--offline", "--no-audit", "--no-fund") })
                true
            }
            "run" -> {
                require(args.size >= 2 && args[1].matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,99}")) &&
                    (args.size == 2 || args[2] == "--"))
                false
            }
            else -> error("TERMINAL_OPERATION_UNSUPPORTED: Use the managed package screen or the interactive shell.")
        }
    }

    private fun started(session: TerminalSession, process: Process) {
        session.process = process
        val observed = MonitoredProcess(session.project.orEmpty(), session.generation, ProcessRole.INTERACTIVE_TERMINAL,
            process, session.started, session.id)
        session.observation = observed
        val diagnostic = CompletableFuture<String?>()
        io.execute { runCatching { session.pump(process.outputStream) } }
        io.execute {
            var failure: String? = null
            try {
                process.errorStream.bufferedReader().use { stream ->
                    val startup = stream.readLine().orEmpty()
                    val identity = readyPattern.matchEntire(startup)
                    failure = when {
                        identity != null -> null
                        startup.startsWith("PTY_EXEC_FAILED") -> "PTY_EXEC_FAILED"
                        else -> "PTY_CREATION_FAILED"
                    }
                    if (identity != null) {
                        observed.accept("NODEHOST_LAUNCHER_PID=${identity.groupValues[1]}")
                        observed.accept("NODEHOST_CHILD_PID=${identity.groupValues[2]}")
                        work.execute {
                            if (session.state == TerminalState.STARTING) {
                                session.state = TerminalState.RUNNING
                                persist()
                            }
                        }
                    }
                    stream.lineSequence().forEach { message ->
                        val size = resizePattern.matchEntire(message)
                        when {
                            size != null -> work.execute {
                                session.columns = size.groupValues[1].toInt()
                                session.rows = size.groupValues[2].toInt()
                                changed()
                            }
                            message == "PTY_RESIZE_FAILED" -> failure = "TERMINAL_RESIZE_FAILED"
                            message == "PTY_RELAY_FAILED" && failure == null -> failure = "TERMINAL_IO_FAILED"
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                failure = "TERMINAL_IO_FAILED"
            } finally {
                diagnostic.complete(failure)
            }
        }
        io.execute {
            val bytes = ByteArray(16 * 1024)
            val delivered = runCatching {
                process.inputStream.use { stream ->
                    while (true) {
                        val count = stream.read(bytes)
                        if (count < 0) break
                        session.buffer.append(bytes, count)
                        changed()
                    }
                }
            }.isSuccess
            val status = process.waitFor()
            val failure = diagnostic.get() ?: if (delivered) null else "TERMINAL_OUTPUT_FAILED"
            work.execute { finish(session, status, failure) }
        }
    }

    private fun finish(session: TerminalSession, exit: Int?, error: String?) {
        session.stopInput()
        session.process = null
        session.exit = exit
        session.error = error
        session.state = if (error == null) TerminalState.EXITED else TerminalState.FAILED
        val keep = session.retainOutput && prefs.settings()["persistOutput"] == true
        val data = if (keep) session.buffer.read(0, 2 * 1024 * 1024) else null
        if (data != null) runCatching {
            ensureDirectory(prefs.directory)
            val file = transcript(session.id)
            val staged = File(prefs.directory, "${session.id}.tmp")
            DataOutputStream(staged.outputStream()).use {
                it.writeLong(data.start)
                it.write(data.bytes)
            }
            check(staged.renameTo(file))
        }.onFailure { transcript(session.id).delete() }
        io.execute {
            runCatching { ProjectPathResolver.deleteTree(File(temporary, session.id)) }
        }
        session.project?.let {
            refresh(it)
            reportSourceActivity(it)
        }
        persist()
    }

    private fun write(session: TerminalSession, bytes: ByteArray) {
        check(session.state == TerminalState.RUNNING) { "TERMINAL_SESSION_EXITED: The terminal is not accepting input." }
        session.queue('I'.code, bytes)
        if (bytes.any { it == '\n'.code.toByte() || it == '\r'.code.toByte() })
            session.project?.let(::reportSourceActivity)
    }

    private fun reportSourceActivity(project: String) {
        if (!pendingSourceEvents.add(project)) return
        work.schedule({
            if (pendingSourceEvents.remove(project)) sourceActivity(project)
        }, 1200, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun closeAll() { sessions.values.filter { it.active }.forEach(::close) }
    fun keepInBackground() = prefs.settings()["keepInBackground"] == true
    fun activeCount() = sessions.values.count { it.active }
    fun liveFor(project: String) = sessions.values.filter { it.active && it.project == project }
    fun closeProject(project: String) = liveFor(project).forEach(::close)
    fun removeProject(project: String) {
        loadRecent()
        sessions.values.filter { it.project == project }.map { it.id }.forEach(::forget)
        pendingSourceEvents.remove(project)
        prefs.saveHistory(project, emptyList())
        persist()
    }
    fun mutationActive(project: String) = liveFor(project).any { it.mutation }
    fun targets() = sessions.values.filter { it.active }.mapNotNull {
        it.observation?.let { observed -> ProcessTarget(observed, it.title, it.state.name) }
    }

    private fun close(session: TerminalSession) {
        if (!session.active || session.state == TerminalState.CLOSING) return
        session.state = TerminalState.CLOSING
        session.stopInput()
        persist()
    }

    fun detach(owner: String) {
        sessions.values.filter { it.attachment == owner }.forEach { it.attachment = null }
    }

    fun tick(now: Long) {
        if (pendingCheck || now - lastCheck < 2000 || pathChanges.isEmpty()) return
        lastCheck = now
        val ids = pathChanges.keys.toList()
        pendingCheck = true
        io.execute {
            val results = ids.associateWith { runCatching { fingerprint(it) }.getOrNull() }
            work.execute {
                for ((id, value) in results) if (value != null && id in pathChanges) refresh(id, value)
                pendingCheck = false
            }
        }
    }

    private fun refresh(id: String, current: Map<String, String>? = runCatching { fingerprint(id) }.getOrNull()) {
        if (current == null) return
        val previous = pathChanges.put(id, current).orEmpty()
        val paths = (previous.keys + current.keys).filterTo(mutableSetOf()) { previous[it] != current[it] }
        if (paths.isNotEmpty()) reconcile(id, paths)
        if (liveFor(id).isEmpty()) pathChanges.remove(id)
    }

    private fun find(args: Map<*, *>): TerminalSession {
        val session = sessions[args["sessionId"] as? String]
            ?: error("TERMINAL_SESSION_NOT_FOUND: This session is no longer available.")
        check((args["generation"] as? Number)?.toLong() == session.generation) {
            "TERMINAL_GENERATION_CHANGED: Refresh this terminal session."
        }
        return session
    }

    private fun history(method: String, args: Map<*, *>): Any? {
        val mode = prefs.settings()["historyMode"]
        if (mode == "off") return emptyList<String>()
        val session = find(args)
        val project = session.project?.takeIf { mode == "project" }
        val commands = (if (project != null) prefs.projectHistory(project)
            else sessionHistory[session.id].orEmpty()).toMutableList()
        when (method) {
            "history.clear" -> commands.clear()
            "history.remember" -> {
                require(args["confirmed"] == true) { "TERMINAL_PERMISSION_DENIED: Confirm saving this command." }
                val command = args["command"] as? String ?: ""
                require(command.isNotBlank() && command.length <= 1024 && command.none { it.isISOControl() })
                commands.remove(command)
                commands.add(0, command)
            }
        }
        val retained = commands.take(prefs.settings().getValue("historyLimit") as Int)
        if (project != null) {
            if (method != "history.list") prefs.saveHistory(project, retained)
        } else if (session.active) sessionHistory[session.id] = retained.toMutableList()
        val query = (args["query"] as? String).orEmpty().take(1024)
        return retained.filter { it.contains(query, ignoreCase = true) }
    }

    private fun loadRecent() {
        if (loaded) return
        loaded = true
        val rows = prefs.recent()
        val interrupted = temporary.listFiles().orEmpty().filter { file ->
            runCatching { UUID.fromString(file.name) }.isSuccess
        }
        io.execute { interrupted.forEach { file -> runCatching { ProjectPathResolver.deleteTree(file) } } }
        val settings = prefs.settings()
        for (index in 0 until minOf(rows.length(), RECENT)) runCatching {
            val row = rows.getJSONObject(index)
            val id = row.getString("sessionId")
            UUID.fromString(id)
            val session = TerminalSession(id, row.getLong("generation"), TerminalType.valueOf(row.getString("sessionType")),
                row.optString("projectId").ifEmpty { null }, home, row.optString("workingDirectory"),
                row.getString("title"), row.getInt("columns"), row.getInt("rows"), null, false,
                settings["persistOutput"] == true, (settings.getValue("outputKiB") as Int) * 1024, row.getLong("startedAt"))
            val state = TerminalState.valueOf(row.getString("state"))
            session.state = if (state in setOf(TerminalState.EXITED, TerminalState.FAILED)) state else TerminalState.FAILED
            session.error = if (state != session.state) "TERMINAL_INTERRUPTED" else row.optString("error").ifEmpty { null }
            session.exit = row.optInt("exitCode", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
            val file = transcript(id)
            if (session.retainOutput && file.canonicalFile == file.absoluteFile &&
                file.isFile && file.length() in 8..(8 + 2L * 1024 * 1024)) {
                DataInputStream(file.inputStream()).use { stream ->
                    val offset = stream.readLong()
                    val bytes = ByteArray((file.length() - 8).toInt())
                    stream.readFully(bytes)
                    session.buffer.restore(offset, bytes)
                }
            }
            sessions[id] = session
        }
    }

    private fun forget(id: String) {
        sessions.remove(id)?.buffer?.clear()
        sessionHistory.remove(id)
        transcript(id).delete()
        if (prefs.last() == id) prefs.viewed(null)
    }

    private fun persist() {
        val completed = sessions.values.filter { !it.active }
        completed.dropLast(RECENT - activeCount()).forEach { forget(it.id) }
        prefs.saveRecent(sessions.values.map { it.snapshot() })
        changed()
    }

    private fun transcript(id: String) = File(prefs.directory, "$id.bin")

    private fun resolve(project: File, relative: String, directory: Boolean): File {
        try {
            val resolver = ProjectPathResolver(project)
            val path = File(project, relative).absoluteFile
            val actual = if (directory) resolver.directory(relative) { it.canonicalFile }
                else resolver.entry(relative) { ProjectPathResolver.checkRegular(ProjectPathResolver.stat(it)); it.canonicalFile }
            require(path == actual) { "PATH_OUTSIDE_PROJECT: Select a path inside the project." }
            return actual
        } catch (error: FileFailure) {
            throw IllegalArgumentException("${error.code}: ${error.message}")
        }
    }

    private fun ensureDirectory(file: File): File {
        check(file.canonicalFile == file.absoluteFile && (file.isDirectory || file.mkdirs() || file.isDirectory))
        return file
    }

    private fun validTitle(value: Any?): String = (value as? String).orEmpty().trim().also {
        require(it.length in 1..80 && it.none(Char::isISOControl)) { "INVALID_ARGUMENT: Enter a title of 1 to 80 characters." }
    }

    private fun dimension(args: Map<*, *>, key: String, default: Int): Int {
        if (key !in args) return default
        return (args[key] as? Int ?: -1).also { require(it in 2..500) { "INVALID_ARGUMENT: Invalid terminal size." } }
    }

    private companion object {
        const val RECENT = 12
        val readyPattern = Regex("PTY_READY ([0-9]+) ([0-9]+)")
        val resizePattern = Regex("PTY_SIZE ([0-9]+) ([0-9]+)")
    }
}
