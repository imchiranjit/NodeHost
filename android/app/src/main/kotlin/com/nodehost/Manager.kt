package com.nodehost

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Manager(private val ctx: Context) {
    val work = Executors.newSingleThreadScheduledExecutor()
    private val readers = Executors.newCachedThreadPool()
    private val base = File(ctx.filesDir, "nodehost").apply { mkdirs() }
    private val projects = File(base, "projects").apply { mkdirs() }
    private val store = Store.open(ctx)
    private val db = store.projects()
    private val importer = Importer(ctx, base)
    private val runtime = File(ctx.applicationInfo.nativeLibraryDir, "libnode_exec.so")
    private val launcher = File(ctx.applicationInfo.nativeLibraryDir, "libnh_launch.so")
    private val npm = File(base, "runtime/npm/bin/npm-cli.js")
    private val npmAssetRevision by lazy {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime.toString()
    }
    private val runs = mutableMapOf<String, Run>()
    private val states = ServerStateMachine()
    private val registry = ProcessRegistry()
    private var generation = System.currentTimeMillis() * 1000
    private val errors = mutableMapOf<String, String>()
    private val logsLock = Any()
    val tunnels = TunnelManager(
        TunnelRepository(store.tunnels()), TunnelRuntime(ctx, launcher), work, readers,
        { id -> File(folder(id), "tunnel") },
        { id -> config(id).getInt("port") },
        ::tunnelReadyPort,
    )
    private data class Run(val process: Process, val port: Int, val started: Long,
                           val install: Boolean, val generation: Long, var stopping: Boolean = false, var restart: Boolean = false,
                           var failure: String? = null,
                           var waitingForTunnel: Boolean = false)
    init {
        work.scheduleWithFixedDelay({ runCatching { tick() } }, 200, 350, TimeUnit.MILLISECONDS)
    }
    fun info() = mapOf("available" to (runtime.canExecute() && launcher.canExecute()), "abi" to android.os.Build.SUPPORTED_ABIS.first(),
        "npmAvailable" to (npm.isFile || runCatching { ctx.assets.list("runtime/npm/bin")?.contains("npm-cli.js") == true }.getOrDefault(false)),
        "maxConcurrent" to 3)
    private fun folder(id: String): File {
        require(UUID.fromString(id).toString() == id) { "Invalid project ID" }
        return File(projects, id)
    }
    private fun config(id: String) = JSONObject(requireNotNull(db.get(id)) { "Project not found" }.configuration)
    private fun source(id: String) = File(folder(id), "source")
    private fun busy(id: String) = runs.containsKey(id)
    private fun validate(data: Map<*, *>, root: File): JSONObject {
        val name = data["name"]?.toString()?.trim().orEmpty()
        require(name.isNotBlank() && name.length <= 100) { "Invalid project name" }
        val port = data["port"].toString().toIntOrNull() ?: 0
        require(port in 1024..65535) { "Port must be between 1024 and 65535" }
        val host = data["host"]?.toString() ?: "127.0.0.1"
        require(host in listOf("127.0.0.1", "0.0.0.0")) { "Invalid host" }
        val entry = data["entryPath"]?.toString().orEmpty()
        require(Importer.entry(root, entry).isFile) { "Entry file is missing" }
        val env = JSONObject()
        (data["environment"] as? Map<*, *>)?.forEach { (key, value) ->
            val k = key.toString()
            require(k.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) &&
                k !in setOf("PORT","HOST","PATH","HOME","TMPDIR","LD_PRELOAD","LD_LIBRARY_PATH","NODE_OPTIONS") &&
                !k.startsWith("npm_config_", true)) { "Reserved or invalid variable: $k" }
            require(value is String && !value.contains('\u0000') && value.length <= 8192) { "Invalid environment value" }
            env.put(k, value)
        }
        return JSONObject().put("name", name).put("port", port).put("host", host).put("entryPath", entry).put("environment", env)
    }
    fun inspect(uri: String) = importer.inspect(uri)
    fun discard(id: String) = importer.discard(id)
    fun commit(inspectionId: String, data: Map<*, *>): String {
        val root = importer.root(inspectionId)
        val config = validate(data, root)
        val id = UUID.randomUUID().toString()
        val target = folder(id).apply { mkdirs() }
        try {
            require(root.renameTo(File(target, "source"))) { "Cannot move imported project" }
            val pkg = JSONObject(File(source(id), "package.json").readText())
            config.put("packageName", pkg.optString("name")).put("version", pkg.optString("version"))
            val hasDeps = listOf("dependencies", "devDependencies", "optionalDependencies").any { (pkg.optJSONObject(it)?.length() ?: 0) > 0 }
            config.put("dependencyState", if (hasDeps) "NEEDS_INSTALL" else "READY")
            db.put(ProjectRow(id, config.toString()))
        } catch (e: Exception) { target.deleteRecursively(); throw e }
        finally { importer.discard(inspectionId) }
        return id
    }
    fun update(id: String, data: Map<*, *>) {
        require(!busy(id)) { "Stop the server first" }
        val old = config(id)
        val next = validate(data, source(id))
        for (k in listOf("packageName", "version", "dependencyState")) next.put(k, old.opt(k))
        db.put(ProjectRow(id, next.toString()))
    }
    fun list(): List<Map<String, Any?>> = db.all().map { row ->
        val run = runs[row.id]
        JSONObject(row.configuration).toMap().toMutableMap().apply {
            put("id", row.id); put("state", states[row.id].name)
            put("generation", run?.takeUnless { it.install }?.generation); put("jobState", if (run?.install == true) "INSTALLING" else null)
            put("error", errors[row.id]); put("uptimeSeconds", if (run != null && !run.install) (SystemClock.elapsedRealtime() - run.started)/1000 else 0)
        }
    }
    fun export(id: String, uri: String) {
        require(!busy(id)) { "Stop the project before exporting" }
        config(id)
        val root = source(id).canonicalFile
        val out = requireNotNull(ctx.contentResolver.openOutputStream(android.net.Uri.parse(uri), "wt"))
        java.util.zip.ZipOutputStream(out).use { zip ->
            root.walkTopDown().onEnter { dir ->
                dir.canonicalFile.path.startsWith(root.path) && !java.nio.file.Files.isSymbolicLink(dir.toPath()) &&
                    (dir == root || dir.name !in setOf("node_modules", ".git"))
            }.filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) && !it.name.startsWith(".env") }.forEach { file ->
                require(file.canonicalPath.startsWith(root.path + File.separator)) { "Unsafe export path" }
                zip.putNextEntry(java.util.zip.ZipEntry(file.relativeTo(root).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
    fun remove(id: String) {
        require(!busy(id)) { "Stop the server first" }
        config(id)
        tunnels.remove(id)
        db.remove(id); folder(id).deleteRecursively(); states.remove(id); errors.remove(id)
    }
    private fun log(id: String, line: String) = synchronized(logsLock) {
        val project = folder(id)
        if (!project.isDirectory) return@synchronized
        val dir = File(project, "logs").apply { mkdirs() }
        val file = File(dir, "current.log")
        if (file.length() > 2 * 1024 * 1024) {
            File(dir, "previous.log").delete()
            file.renameTo(File(dir, "previous.log"))
        }
        file.appendText("${System.currentTimeMillis()} ${line.take(8192)}\n")
    }
    fun readLogs(id: String): String = synchronized(logsLock) {
        config(id)
        val file = File(folder(id), "logs/current.log")
        if (!file.isFile) "" else java.io.RandomAccessFile(file, "r").use { f ->
            val size = minOf(f.length(), 65536).toInt()
            val buf = ByteArray(size); f.seek(f.length() - size); f.readFully(buf); String(buf, Charsets.UTF_8)
        }
    }
    private fun copyAssets(path: String, target: File) {
        val children = ctx.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            target.parentFile!!.mkdirs()
            ctx.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
        } else { target.mkdirs(); children.forEach { copyAssets("$path/$it", File(target, it)) } }
    }
    private fun ready(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 150) }; true
    }.getOrDefault(false)
    private fun tunnelReadyPort(id: String): Int? {
        val run = runs[id] ?: return null
        return run.port.takeIf {
            !run.install && !run.stopping && run.process.isAlive && states[id] == ServerState.RUNNING && ready(it)
        }
    }

    private fun launch(id: String, install: Boolean) {
        require(!busy(id)) { "Project is busy" }
        require(runs.size < 3) { "Concurrent process limit reached" }
        require(runtime.canExecute() && launcher.canExecute()) { "RUNTIME_UNAVAILABLE: package Android Node and launcher using scripts/prepare_runtime.sh" }
        val cfg = config(id)
        val port = cfg.getInt("port")
        val root = source(id)
        val args = mutableListOf(launcher.absolutePath, "--controlled", "5000", runtime.absolutePath)
        if (install) {
            val npmRoot = npm.parentFile!!.parentFile!!
            val complete = File(npmRoot, ".complete")
            if (!npm.isFile || !complete.isFile || complete.readText() != npmAssetRevision) {
                require(npmRoot.deleteRecursively()) { "Cannot refresh bundled npm" }
                copyAssets("runtime/npm", npmRoot)
                require(npm.isFile) { "Bundled npm unavailable" }
                complete.writeText(npmAssetRevision)
            }
            args += listOf(
                npm.absolutePath,
                if (File(root, "package-lock.json").isFile) "ci" else "install",
                "--ignore-scripts",
                "--no-audit",
                "--no-fund"
            )
        } else {
            require(cfg.optString("dependencyState") == "READY") { "Install dependencies first" }
            args += Importer.entry(root, cfg.getString("entryPath")).absolutePath
        }
        val tmp = File(folder(id), "tmp").apply { mkdirs() }
        val home = File(folder(id), "home").apply { mkdirs() }
        val pb = ProcessBuilder(args).directory(root)
        val env = pb.environment(); env.clear()
        env.putAll(mapOf("PATH" to "/system/bin", "HOME" to home.absolutePath, "TMPDIR" to tmp.absolutePath,
            "PORT" to port.toString(), "HOST" to cfg.getString("host"), "npm_config_cache" to File(home,"npm-cache").absolutePath,
            "NODE_ENV" to "production"))
        if (install) { env.remove("NODE_ENV"); env["npm_config_include"] = "dev" }
        else cfg.getJSONObject("environment").keys().forEach { k -> env[k] = cfg.getJSONObject("environment").getString(k) }
        log(id, if (install) "[manager] Installing dependencies (scripts disabled)" else "[manager] Starting on port $port")
        if (!install) registry.reserve(id, port)
        val process = try { pb.start() } catch (e: Exception) {
            if (!install) registry.release(id, port)
            throw e
        }
        val run = Run(process, port, SystemClock.elapsedRealtime(), install, ++generation)
        runs[id] = run
        if (!install) states.transition(id, ServerState.STARTING)
        errors.remove(id)
        val secrets = cfg.getJSONObject("environment").toMap().values.filterIsInstance<String>().filter { it.isNotEmpty() }
        listOf("stdout" to process.inputStream, "stderr" to process.errorStream).forEach { (tag, stream) ->
            readers.execute {
                runCatching {
                    stream.bufferedReader().use { reader ->
                        val buffer = CharArray(2048); val line = StringBuilder()
                        fun flush() {
                            if (line.isEmpty()) return
                            var safe = line.toString(); secrets.forEach { safe = safe.replace(it, "[REDACTED]") }
                            log(id, "[$tag] $safe"); line.setLength(0)
                        }
                        while (true) {
                            val n = reader.read(buffer); if (n < 0) break
                            for (i in 0 until n) { if (buffer[i] == '\n' || line.length >= 8192) flush(); if (buffer[i] != '\n') line.append(buffer[i]) }
                        }
                        flush()
                    }
                }
            }
        }
    }
    fun start(id: String) {
        if (runs[id]?.let { !it.install && !it.stopping } == true) return
        launch(id, false)
    }
    fun install(id: String) {
        require(!busy(id)) { "Project is busy" }
        val cfg = config(id); cfg.put("dependencyState", "NEEDS_INSTALL"); db.put(ProjectRow(id,cfg.toString()))
        launch(id,true)
    }
    fun stop(id: String, restart: Boolean = false) {
        val run = runs[id] ?: run { if (restart) start(id) else { states.transition(id, ServerState.STOPPED); errors.remove(id) }; return }
        require(!restart || !run.install) { "Cannot restart an installation" }
        run.restart = restart
        tunnels.stop(id)
        if (!run.stopping) {
            run.stopping = true
            if (!run.install) states.transition(id, ServerState.STOPPING)
            run.waitingForTunnel = tunnels.active(id)
            if (!run.waitingForTunnel) stopProcess(run)
        }
    }

    private fun stopProcess(run: Run) {
        run.waitingForTunnel = false
        run.process.outputStream.close()
    }

    fun stopAll() {
        tunnels.stopAll()
        runs.keys.toList().forEach { stop(it) }
    }
    fun activeCount() = runs.size
    private fun tick() {
        tunnels.tick()
        for ((id, run) in runs.toMap()) {
            if (!run.process.isAlive) {
                if (tunnels.active(id)) {
                    tunnels.stop(id)
                    continue
                }
                val code = run.process.exitValue()
                runs.remove(id)
                if (!run.install) registry.release(id, run.port)
                if (run.install) {
                    val cfg = config(id)
                    cfg.put("dependencyState", if (code == 0 && !run.stopping) "READY" else "NEEDS_INSTALL")
                    db.put(ProjectRow(id, cfg.toString()))
                }
                val success = run.failure == null && (run.stopping || (run.install && code == 0))
                if (!run.install) states.transition(id, if (success) ServerState.STOPPED else ServerState.FAILED)
                if (!success) errors[id] = run.failure ?: "Process exited with code $code"
                log(id, "[manager] Process exited ($code)")
                if (run.restart && run.failure == null) runCatching { start(id) }.onFailure { states.transition(id, ServerState.FAILED); errors[id] = it.message ?: "Restart failed" }
            } else if (run.stopping) {
                if (run.waitingForTunnel) {
                    if (!tunnels.active(id)) stopProcess(run)
                }
            } else if (!run.install && states[id] == ServerState.STARTING) {
                if (ready(run.port)) states.transition(id, ServerState.RUNNING)
                else if (SystemClock.elapsedRealtime() - run.started > 20000) {
                    run.failure = "START_TIMEOUT: configured port did not respond"; stop(id)
                }
            }
        }
    }
    companion object {
        @Volatile private var instance: Manager? = null
        fun get(context: Context): Manager = instance ?: synchronized(this) {
            instance ?: Manager(context.applicationContext).also { instance = it }
        }
    }
}
