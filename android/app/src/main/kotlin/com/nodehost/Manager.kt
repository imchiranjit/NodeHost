package com.nodehost

import android.content.Context
import com.nodehost.packages.*
import com.nodehost.monitoring.*
import android.os.SystemClock
import com.nodehost.files.*
import com.nodehost.git.*
import com.nodehost.terminal.TerminalEvents
import com.nodehost.terminal.TerminalManager
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Manager(private val ctx: Context) {
    val work = Executors.newSingleThreadScheduledExecutor()
    private val readers = Executors.newCachedThreadPool()
    private val base = File(ctx.filesDir.canonicalFile, "nodehost").apply { mkdirs() }
    private val store = Store.open(ctx)
    private val db = store.projects()
    private val history = store.executions()
    val environment = EnvironmentManager(store)
    private val projects = ProjectRepository(ctx, base, store, environment)
    private val restartBudgets = mutableMapOf<String, RestartBudget>()
    private val retries = mutableMapOf<String, Retry>()
    private data class Retry(val due: Long, val attempt: Int, val reason: String, val restoreTunnel: Boolean)

    val runtimeManager = RuntimeManager(ctx, base)
    private val runtime = runtimeManager.node
    private val launcher = runtimeManager.launcher
    private val registryConfiguration = RegistryConfiguration(store.packages())
    private val dependencies = DependencyManager(store.dependencies(), runtimeManager, registryConfiguration::fingerprint)
    private val runs = mutableMapOf<String, Run>()
    private val states = ServerStateMachine()
    private val registry = ProcessRegistry()
    private val healthMonitor = HealthMonitor()
    private val healthWorkers = Executors.newFixedThreadPool(8)
    private var generation = System.currentTimeMillis() * 1000
    private val errors = mutableMapOf<String, String>()
    val settings = HostingSettings(ctx)
    val events = EventStream()
    internal val media by lazy { com.nodehost.media.MediaManager(ctx, File(base, "media"), store.media(), runtimeManager, events, ::source) }
    private val bulk = BulkOperations(events)
    private val fileCommands = FileCommands(ctx, events, runtime)
    private val fileWorker = Executors.newSingleThreadExecutor()
    private val watchWorker = Executors.newSingleThreadExecutor()
    private val fileUses = mutableMapOf<String, Int>()
    private val fileWrites = mutableMapOf<String, Int>()
    private val fileRestarts = mutableMapOf<String, Pair<Long, String>>()
    private data class Watch(
        var snapshot: Map<String, Pair<Long, Long>>? = null, var pending: Boolean = false,
        var next: Long = 0, var lastRestart: Long? = null, var suspended: Boolean = false,
    )
    private val watches = mutableMapOf<String, Watch>()
    private val fileRestartReasons = mutableMapOf<String, String>()

    private var maintenance = false
    private val runtimeWorker = Executors.newSingleThreadExecutor()
    val logs = LogManager({ id -> File(folder(id), "logs") }, settings, events)
    internal val monitoring = MonitoringManager(ctx, base, store, events, ::resourceAction)
    private val resourceRestarts = mutableMapOf<String, ArrayDeque<Long>>()
    private val packages = PackageManager(ctx, base, runtimeManager, store, events, logs, dependencies, registryConfiguration,
        monitoring::invalidateStorage) { work.execute(it) }
    internal val terminalEvents = TerminalEvents()
    internal val terminal: TerminalManager = TerminalManager(ctx, base, work, runtimeManager, ::source,
        { config(it).optString("name", "Project Terminal") }, { id ->
            val cfg = config(id)
            mapOf("PORT" to cfg.getInt("port").toString(), "HOST" to cfg.getString("host"), "NODE_ENV" to "development")
        }, environment::loadNamed, { id ->
            require(!maintenance && id !in fileUses && !busy(id) && !packages.uses(id) && !terminalMutationActive(id) && !git.mutating(id)) {
                "PACKAGE_OPERATION_BUSY: Stop the managed server and wait for project package operations."
            }
        }, ::terminalManifestFingerprint, { id, paths ->
            if (!packages.reserved(id)) reconcileSourceChange(id, paths)
            monitoring.invalidateStorage()
        }, { id ->
            if (File(source(id), ".git").exists()) events.emit("git.statusChanged", id)
        }, terminalEvents::notifyChanged)

    internal val git = GitManager(ctx, base, launcher, store.git(), projects, events, work, object : GitProjectLifecycle {
        override fun reserve(project: String, worktree: Boolean, stopAuthorized: Boolean) {
            if (maintenance || project in fileWrites || packages.uses(project) || terminal.liveFor(project).isNotEmpty())
                gitError("GIT_OPERATION_BUSY", "Close project terminals and wait for active file or package jobs.")
            if (worktree && (busy(project) || tunnels.active(project))) {
                if (!stopAuthorized) gitError("GIT_SERVER_RUNNING", "Authorize stopping this server and its tunnel before changing source files.")
                stop(project)
                if (tunnels.active(project)) tunnels.stop(project)
            }
        }

        override fun stopped(project: String) = !busy(project) && !tunnels.active(project)
        override fun fingerprint(project: String) = terminalManifestFingerprint(project)
        override fun reconcile(project: String, before: Map<String, String>) {
            val after = runCatching { terminalManifestFingerprint(project) }.getOrDefault(emptyMap())
            val changed = (before.keys + after.keys).filterTo(mutableSetOf()) { before[it] != after[it] }
            if (changed.isNotEmpty()) reconcileSourceChange(project, changed)
            monitoring.invalidateStorage()
        }

        override fun validate(project: String) {
            val cfg = config(project)
            val root = source(project)
            val launch = LaunchConfig(root, cfg)
            if (File(root, ".git/MERGE_HEAD").exists())
                gitError("GIT_MERGE_CONFLICT", "Finish the active merge before deployment.")
            val manifest = File(launch.directory, "package.json")
            if (!manifest.isFile || manifest.canonicalFile != manifest.absoluteFile || manifest.length() > 1024 * 1024)
                gitError("DEPLOYMENT_VALIDATION_FAILED", "Review package.json in the configured working directory.")
            JSONObject(manifest.readText())
        }

        override fun install(project: String): String? {
            if (dependency(project).status in setOf("READY", "NOT_REQUIRED")) return null
            return this@Manager.install(project, gitDeployment = true)
        }

        override fun installState(project: String, job: String) =
            (packages.local(project, "job.status", mapOf("jobId" to job)) as? Map<*, *>)?.get("state") as? String

        override fun cancelInstall(project: String, job: String) {
            if (packages.reserved(project)) this@Manager.cancelInstall(project, job)
        }

        override fun launch(project: String) { this@Manager.launch(project, gitDeployment = true) }
        override fun serverState(project: String) = states[project].name
        override fun stop(project: String) { this@Manager.stop(project) }
        override fun restoreTunnel(project: String) = tunnels.start(project, confirmed = true)
        override fun tunnelState(project: String) = tunnels.snapshot(project)
    })

    private fun terminalMutationActive(id: String) = terminal.mutationActive(id)

    private fun terminalManifestFingerprint(id: String): Map<String, String> {
        val cfg = config(id)
        val root = source(id)
        val launchDirectory = dependencyDirectory(id, cfg)
        return listOf(root, launchDirectory).distinct().flatMap { directory ->
            (PackageManifest.inputs + ".npmrc").map { name ->
                val file = File(directory, name)
                file.relativeTo(root).invariantSeparatorsPath to when {
                    !file.isFile || file.canonicalFile != file.absoluteFile -> "-"
                    file.length() > 8 * 1024 * 1024 -> "${file.length()}:${file.lastModified()}"
                    else -> file.inputStream().use(RuntimeManager::hash)
                }
            }
        }.toMap()
    }

    private var nextPrune = 0L
    val tunnels = TunnelManager(
        TunnelRepository(store.tunnels()), TunnelRuntime(ctx, launcher), work, readers,
        { id -> File(folder(id), "tunnel") },
        { id -> config(id).getInt("port") },
        ::tunnelReadyPort, { settings.read().tunnels }, events,
    )
    private data class Run(val observed: MonitoredProcess, val process: Process, val port: Int, val started: Long,
                           val generation: Long, val runId: String, val restartCount: Int,
                           val health: HealthConfig, val startupTimeout: Long, val policy: RestartPolicy, val restoreOnCrash: Boolean,
                           var restoreTunnel: Boolean,
                           var pendingProbe: Boolean = false, var nextProbe: Long = 0,
                           var successCount: Int = 0, var failureCount: Int = 0,
                           var lastSuccess: Long? = null, var probeResult: HealthMonitor.Result? = null,
                           var healthObservedAt: Long? = null, var resourceReason: String? = null,
                           var healthySince: Long? = null, var stopping: Boolean = false, var restart: Boolean = false,
                           var failure: String? = null,
                           var waitingForTunnel: Boolean = false, var exitedAt: Long? = null)
    init {
        work.execute {
            runCatching {
                store.runInTransaction {
                    history.endInterrupted(System.currentTimeMillis())
                    history.resetIntents()
                    store.dependencies().interrupt()
                    packages.reconcile()
                }
                runCatching { store.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() } }
                val telemetry = File(base, "monitor-telemetry")
                if (telemetry.canonicalFile == telemetry.absoluteFile && telemetry.isDirectory)
                    telemetry.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9]+\\.json(?:\\.active|\\.sample)?")) }
                        .forEach { it.delete() }
                val ids = db.all().mapTo(hashSetOf()) { it.id }
                val orphanCount = projects.orphanCount(ids)
                if (orphanCount > 0) events.emit("runtime.warning", payload = mapOf("orphanProjectDirectories" to orphanCount))
            }.onFailure { error ->
                android.util.Log.e("NodeHost", "Could not reconcile supervisor storage", error)
            }
        }
        work.scheduleWithFixedDelay({
            runCatching { tick() }.onFailure {
                android.util.Log.e("NodeHost", "Supervisor reconciliation failed", it)
            }
        }, 200, 350, TimeUnit.MILLISECONDS)
    }
    fun info() = runtimeManager.info() + ("maxConcurrent" to settings.read().servers)
    fun verifyRuntime(repair: Boolean, completed: (Result<Map<String, Any?>>) -> Unit) {
        require(!maintenance) { "BUSY: Runtime maintenance is already active" }
        if (repair) {
            require(activeCount() == 0 && !packages.hasQueries() && tunnels.activeCount() == 0) { "INVALID_STATE: Stop servers and jobs before repairing npm" }
        }
        maintenance = true
        runtimeWorker.execute {
            val result = runCatching {
                if (repair) runtimeManager.npm(repair = true)
                runtimeManager.verify()
            }
            work.execute {
                maintenance = false
                val details = result.getOrNull()
                if (details?.get("ok") != true) events.emit("runtime.warning", payload = details ?: mapOf("error" to "Runtime verification failed"))
                completed(result)
            }
        }
    }
    private fun folder(id: String) = projects.folder(id)
    private fun config(id: String) = projects.config(id)
    private fun source(id: String) = projects.source(id)
    private fun busy(id: String) = id in runs || id in retries

    fun inspect(uri: String) = projects.inspect(uri)
    fun discard(id: String) = projects.discard(id)
    fun commit(inspectionId: String, data: Map<*, *>) = projects.commit(inspectionId, data).also { monitoring.invalidateStorage() }

    fun update(id: String, data: Map<*, *>) {
        require(!git.mutating(id)) { "GIT_OPERATION_BUSY: Wait for Source Control to finish." }
        require(id !in fileWrites && !packages.uses(id)) { "FILE_BUSY: Wait for the project operation to finish" }
        require(!busy(id)) { "INVALID_STATE: Stop the server first" }
        projects.update(id, data)
    }

    fun list(): List<Map<String, Any?>> = db.all().map { row ->
        val run = runs[row.id]
        JSONObject(row.configuration).toMap().toMutableMap().apply {
            put("id", row.id); put("state", states[row.id].name)
            put("tunnelPhase", tunnels.phase(row.id).name)
            put("scripts", runCatching {
                val root = source(row.id)
                val dir = get("workingDirectory") as? String ?: "."
                LaunchConfig.scripts(if (dir == ".") root else Importer.entry(root, dir)).keys().asSequence().toList()
            }.getOrDefault(emptyList()))
            retries[row.id]?.let {
                put("retryAttempt", it.attempt)
                put("restartReason", it.reason)
                put("nextRetryMs", (it.due - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            }
            put("health", healthSnapshot(run))
            put("dependencyState", runCatching {
                dependency(row.id, JSONObject(row.configuration)).status
            }.getOrDefault("STALE"))
            put("liveTerminals", terminal.liveFor(row.id).size)
            put("generation", run?.generation); put("jobState", if (packages.reserved(row.id)) "INSTALLING" else null)
            put("launchError", runCatching { LaunchConfig(source(row.id), JSONObject(row.configuration)) }.exceptionOrNull()?.message)
            put("fileRestartReason", fileRestartReasons[row.id])
            put("fileWatchSuspended", watches[row.id]?.suspended == true)
            put("error", errors[row.id]); put("uptimeSeconds", if (run != null) (SystemClock.elapsedRealtime() - run.started)/1000 else 0)
        }
    }
    fun remove(id: String) {
        require(!git.uses(id)) { "GIT_OPERATION_BUSY: Wait for Source Control to finish." }
        require(terminal.liveFor(id).isEmpty()) {
            "TERMINAL_PROJECT_BUSY: Close the live project terminals before deleting the project."
        }
        require(id !in fileUses && !packages.uses(id)) { "FILE_BUSY: Wait for project operations to finish" }
        fileRestarts.remove(id)
        fileRestartReasons.remove(id)
        watches.remove(id)
        require(!busy(id)) { "INVALID_STATE: Stop the server first" }
        config(id)
        tunnels.remove(id)
        projects.remove(id)
        terminal.removeProject(id)
        resourceRestarts.remove(id)
        monitoring.removeProject(id)
        states.remove(id)
        errors.remove(id)
        restartBudgets.remove(id)
    }

    private fun log(id: String, line: String) =
        logs.append(id, "manager", line, runs[id]?.runId, runs[id]?.generation)

    fun readLogs(id: String, query: String = "", stream: String? = null, run: String? = null, export: Boolean = false): String {
        config(id)
        return logs.read(id, query.take(512), stream, run, export)
    }

    fun clearLogs(id: String) {
        monitoring.invalidateStorage()
        config(id)
        logs.clear(id)
    }

    private fun tunnelReadyPort(id: String): Int? {
        val run = runs[id] ?: return null
        return run.port.takeIf {
            !run.stopping && run.process.isAlive && states[id] == ServerState.RUNNING && run.lastSuccess != null && !(run.health.enabled && run.health.type == HealthType.PROCESS_ONLY)
        }
    }

    fun getHistory(id: String, limit: Int) = history.history(id.also { config(it) }, limit.coerceIn(1, 200)).map { it.snapshot() }
    fun clearHistory(id: String, before: Long): Int {
        config(id)
        return history.clear(id, before)
    }

    private fun launch(id: String, retry: Retry? = null, gitDeployment: Boolean = false): String {
        require(gitDeployment || !git.mutating(id)) { "GIT_OPERATION_BUSY: Wait for Source Control to finish." }
        require(!File(source(id), ".git/MERGE_HEAD").exists()) { "GIT_MERGE_CONFLICT: Finish or abort the merge first." }
        require(id !in fileWrites) { "FILE_BUSY: Wait for the source operation to finish" }
        require(!busy(id) && !packages.reserved(id) && !terminal.mutationActive(id)) { "BUSY: Project is busy" }
        require(!maintenance) { "BUSY: Runtime maintenance is in progress" }
        val limits = settings.read()
        require(runs.size < limits.servers) { "CONCURRENCY_LIMIT: Concurrent process limit reached" }
        runtimeManager.checkNode()
        val cfg = config(id)
        val port = cfg.getInt("port")
        val healthConfig = HealthConfig.read(cfg.optJSONObject("healthCheck"))
        val restartPolicy = RestartPolicy.read(cfg.optJSONObject("restartPolicy"))
        require(cfg.optBoolean("enabled", true)) { "INVALID_STATE: Project is disabled" }
        val launchConfig = LaunchConfig(source(id), cfg)
        require(dependency(id).status in setOf("READY", "NOT_REQUIRED")) { "DEPENDENCIES_REQUIRED: Install dependencies first" }
        val args = listOf(launcher.absolutePath, "--controlled",
            cfg.optLong("shutdownTimeoutMs", limits.shutdownMs).toString(), runtime.absolutePath) +
            launchConfig.arguments { runtimeManager.npm() }
        val tmp = File(folder(id), "tmp").apply { mkdirs() }
        val home = File(folder(id), "home").apply { mkdirs() }
        val pb = ProcessBuilder(args).directory(launchConfig.directory)
        val commandPath = if (launchConfig.usesNpm || runtimeManager.media.available) {
            val bin = File(base, "commands").apply { mkdirs() }
            check(bin.canonicalFile == bin.absoluteFile && bin.isDirectory)
            val node = File(bin, "node").toPath()
            val expected = runtime.toPath()
            if (!java.nio.file.Files.isSymbolicLink(node) || java.nio.file.Files.readSymbolicLink(node) != expected) {
                java.nio.file.Files.deleteIfExists(node)
                java.nio.file.Files.createSymbolicLink(node, expected)
            }
            runtimeManager.media.linkCommands(bin)
            bin.absolutePath + ":/system/bin"
        } else "/system/bin"
        val variables = environment.load(id)
        val resourcePolicy = monitoring.policy(id)
        val nextGeneration = ++generation
        val heapLimit = resourcePolicy.nodeHeapLimitMiB.takeIf { resourcePolicy.enabled }
        val existingOptions = variables["NODE_OPTIONS"].orEmpty()
        if (heapLimit != null) {
            require(!LaunchConfig.hasHeapFlag(existingOptions) && !launchConfig.hasHeapOption()) {
                "INVALID_RESOURCE_POLICY: Remove the existing Node heap option or clear the resource policy limit"
            }
        }
        val preload = if (monitoring.settings.telemetry && monitoring.settings.mode != SamplingMode.DISABLED)
            runCatching { runtimeManager.telemetry() }.getOrNull() else null
        val telemetry = preload?.let {
            val dir = File(base, "monitor-telemetry").apply { mkdirs() }
            val file = File(dir, "$nextGeneration.json")
            if (dir.canonicalFile == dir.absoluteFile &&
                runCatching { File(file.path + ".active").createNewFile() }.getOrDefault(false)) file else null
        }
        pb.environment().apply {
            clear()
            putAll(mapOf("PATH" to commandPath, "HOME" to home.absolutePath, "TMPDIR" to tmp.absolutePath,
                "PORT" to port.toString(), "HOST" to cfg.getString("host"),
                "npm_config_cache" to File(home, "npm-cache").absolutePath, "NODE_ENV" to "production"))
            putAll(variables)
            putAll(runtimeManager.media.environment())
            put("NODEHOST_REPORT_LAUNCHER_PID", "1")
            val extra = buildList {
                if (heapLimit != null) add("--max-old-space-size=$heapLimit")
                if (telemetry != null) add("--require \"${preload.absolutePath}\"")
            }
            if (extra.isNotEmpty()) put("NODE_OPTIONS", (extra + existingOptions).joinToString(" ").trim())
            if (telemetry != null) {
                put("NODEHOST_TELEMETRY_FILE", telemetry.absolutePath)
                put("NODEHOST_TELEMETRY_GENERATION", nextGeneration.toString())
                if (launchConfig.usesNpm) put("NODEHOST_TELEMETRY_NPM_WRAPPER", args[4])
                else remove("NODEHOST_TELEMETRY_NPM_WRAPPER")
            } else {
                remove("NODEHOST_TELEMETRY_FILE")
                remove("NODEHOST_TELEMETRY_GENERATION")
                remove("NODEHOST_TELEMETRY_NPM_WRAPPER")
            }
        }
        registry.reserve(id, port)
        val runId = UUID.randomUUID().toString()
        val process = try {
            store.runInTransaction {
                history.begin(ServerRunRow(runId, id, nextGeneration, System.currentTimeMillis(),
                    port = port, restartCount = retry?.attempt ?: 0))
                history.setIntent(ServerIntentRow(id, true))
            }
            pb.start()
        } catch (e: Exception) {
            registry.release(id, port)
            telemetry?.let { File(it.path + ".active").delete() }
            history.finish(runId, System.currentTimeMillis(), 0, null, "launch_failed", "FAILED")
            history.setIntent(ServerIntentRow(id, false))
            throw e
        }
        val started = SystemClock.elapsedRealtime()
        val observed = MonitoredProcess(id, nextGeneration,
            if (launchConfig.usesNpm) ProcessRole.NPM_SCRIPT else ProcessRole.NODE_SERVER, process, started, telemetry = telemetry)
        val run = Run(observed, process, port, started, nextGeneration, runId, retry?.attempt ?: 0,
            healthConfig, cfg.optLong("startupTimeoutMs", limits.startupMs), restartPolicy,
            cfg.optBoolean("restoreTunnelAfterRecovery"), retry?.restoreTunnel == true)
        runs[id] = run
        log(id, "Starting on port $port")
        transition(id, ServerState.STARTING)
        errors.remove(id)
        listOf("stdout" to process.inputStream, "stderr" to process.errorStream).forEach { (tag, stream) ->
            readers.execute {
                runCatching {
                    logs.collect(id, stream, tag, runId, nextGeneration, variables.values,
                        if (tag == "stderr") { line ->
                            val identity = observed.accept(line)
                            if (identity && line.startsWith("NODEHOST_LAUNCHER_PID=")) recordLauncherPid(runId, line)
                            identity
                        } else null)
                }
            }
        }
        return runId
    }

    private fun recordLauncherPid(runId: String, line: String): Boolean {
        if (!line.startsWith("NODEHOST_LAUNCHER_PID=")) return false
        val pid = line.substringAfter('=').toIntOrNull()?.takeIf { it > 1 } ?: return false
        val ticks = runCatching {
            File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19].toLong()
        }.getOrNull()
        work.execute { history.diagnosticPid(runId, pid, ticks) }
        return true
    }

    fun start(id: String) {
        if (id in retries || runs[id]?.let { !it.stopping } == true) return
        restartBudgets.remove(id)
        launch(id)
    }
    private fun dependencyDirectory(id: String, cfg: JSONObject): File {
        val root = source(id)
        if (cfg.optString("launchMode") != "NPM_SCRIPT" && !cfg.optBoolean("managedGitImport")) return root
        return LaunchConfig(root, cfg).directory
    }

    fun dependency(id: String, cfg: JSONObject = config(id)) =
        dependencies.current(id, dependencyDirectory(id, cfg), cfg.optString("dependencyState"))
    fun dependencyStatus(id: String) = dependency(id).let { row ->
        mapOf("status" to row.status, "fingerprint" to row.fingerprint, "jobId" to row.jobId, "error" to row.error)
    }

    fun install(id: String, gitDeployment: Boolean = false): String {
        val root = dependencyDirectory(id, config(id))
        val action = if (listOf("package-lock.json", "npm-shrinkwrap.json").any { File(root, it).isFile })
            PackageAction.CLEAN_INSTALL else PackageAction.INSTALL_ALL
        val job = beginPackage(id, root, OperationRequest.parse(action, emptyMap<String, Any>()), legacy = true, gitDeployment = gitDeployment)
        return job.getValue("jobId") as String
    }

    private fun beginPackage(id: String, root: File, request: OperationRequest, legacy: Boolean = false, gitDeployment: Boolean = false): Map<String, Any?> {
        if (maintenance || (!gitDeployment && git.mutating(id)) || id in fileWrites || (request.action.mutates && terminal.mutationActive(id)) ||
            (!legacy && request.action.mutates && id in fileUses))
            packageError("PACKAGE_OPERATION_BUSY", "Wait for current project and runtime operations to finish.")
        if (request.action.mutates && packages.activeMutations() >= settings.read().installs)
            packageError("PACKAGE_OPERATION_BUSY", "The concurrent package mutation limit was reached.")
        val running = request.action.mutates && busy(id)
        if (running && !request.stop) packageError("PACKAGE_SERVER_RUNNING", "Authorize stopping this server and its tunnel before changing dependencies.")
        if (!legacy && request.action.mutates && root != dependencyDirectory(id, config(id)))
            packageError("PACKAGE_WORKSPACE_UNSUPPORTED", "The package manager currently modifies project-root dependencies only.")
        val snapshot = packages.begin(id, root, folder(id), request, running,
            { running && (busy(id) || tunnels.active(id)) }, { if (running) start(id) }, legacy)
        if (running) stop(id)
        if (legacy) {
            dependencies.begin(id, snapshot.getValue("jobId") as String)
            events.emit("dependency.state", id, payload = dependencyStatus(id))
        }
        return snapshot
    }

    fun packageCommand(method: String, id: String, args: Map<*, *>, complete: (Result<Any?>) -> Unit) {
        config(id)
        val root = source(id)
        val action = PackageManager.actions[method]
        when {
            action != null -> {
                if (action in setOf(PackageAction.CACHE_CLEAR, PackageAction.AUDIT, PackageAction.RESTORE) && !args.bool("confirmed"))
                    packageError("TRUST_REQUIRED", "Confirm this operation before proceeding.")
                val request = OperationRequest.parse(action, args)
                complete(Result.success(beginPackage(id, root, request)))
            }
            method in PackageManager.localMethods -> complete(Result.success(packages.local(id, method, args)))
            else -> {
                if (maintenance && method !in setOf("registry.list", "registry.test"))
                    packageError("PACKAGE_OPERATION_BUSY", "Wait for runtime maintenance.")
                if ((id in fileWrites || terminal.mutationActive(id)) &&
                    method in setOf("listInstalled", "dependencyTree", "listOutdated", "explain"))
                    packageError("PACKAGE_OPERATION_BUSY", "Wait for the file changes to finish.")
                packages.query(id, root, folder(id), method, args, complete)
            }
        }
    }

    fun cancelInstall(id: String, job: String?) {
        config(id)
        packages.cancel(id, job)
    }

    fun stop(id: String, restart: Boolean = false) {
        config(id)
        if (restart && packages.reserved(id)) packageError("PACKAGE_OPERATION_BUSY", "Wait for package changes before restarting.")
        if (!restart) {
            bulk.skipPending(id)
            fileRestarts.remove(id)
            watches.remove(id)
        }
        retries.remove(id)
        restartBudgets.remove(id)
        val run = runs[id] ?: run {
            if (restart) launch(id) else {
                history.setIntent(ServerIntentRow(id, false))
                transition(id, ServerState.STOPPED)
                errors.remove(id)
            }
            return
        }
        run.resourceReason = null
        history.setIntent(ServerIntentRow(id, restart))
        requestStop(id, run, restart)
    }

    private fun requestStop(id: String, run: Run, restart: Boolean = false) {
        run.restart = restart
        tunnels.stop(id)
        if (!run.stopping) {
            run.stopping = true
            transition(id, ServerState.STOPPING)
            run.waitingForTunnel = tunnels.active(id)
            if (!run.waitingForTunnel) stopProcess(run)
        }
    }

    private fun stopProcess(run: Run) {
        run.waitingForTunnel = false
        run.process.outputStream.close()
    }

    fun stopAll() {
        bulk.cancelStarts()
        terminal.closeAll()
        packages.cancelAll()
        tunnels.stopAll()
        media.stopAll()
        (runs.keys + retries.keys).toList().forEach { stop(it) }
    }
    private fun transition(id: String, state: ServerState) {
        if (states[id] == state) return
        states.transition(id, state)
        val retry = retries[id]
        events.emit("server.state", id, runs[id]?.generation, mapOf(
            "state" to state.name, "reason" to retry?.reason, "retryAttempt" to retry?.attempt,
            "nextRetryMs" to retry?.let { maxOf(0L, it.due - SystemClock.elapsedRealtime()) },
        ))
    }

    internal data class HostingStatus(val servers: Int, val tunnels: Int, val npmJobs: Int, val active: Int, val terminals: Int,
                                      val mediaJobs: Int = 0, val servingMedia: Boolean = false)
    internal fun hostingStatus() = HostingStatus(runs.values.count { it.process.isAlive },
        tunnels.activeCount(), packages.activeCount(), activeCount() -
            (if (terminal.keepInBackground()) 0 else terminal.activeCount()), terminal.activeCount(), media.count(), media.isServing())

    fun activeCount() = runs.size + retries.size + bulk.active().size + packages.activeCount() +
        terminal.activeCount() + git.activeCount() + media.count() + (if (media.isServing()) 1 else 0) + (if (maintenance) 1 else 0)
    private fun tick() {
        tunnels.tick()
        val now = SystemClock.elapsedRealtime()
        if (now >= nextPrune) {
            nextPrune = now + 3600000
            history.prune(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(settings.read().historyDays.toLong()))
        }
        for ((id, retry) in retries.toMap()) {
            if (now < retry.due || id in fileWrites || git.mutating(id)) continue
            retries.remove(id)
            runCatching { launch(id, retry) }.onFailure {
                transition(id, ServerState.FAILED)
                history.setIntent(ServerIntentRow(id, false))
                errors[id] = it.message ?: "Recovery launch failed"
            }
        }
        for ((id, run) in runs.toMap()) {
            if (!run.process.isAlive) {
                if (run.exitedAt == null) run.exitedAt = now
                if (tunnels.active(id)) {
                    if (!run.stopping && run.restoreOnCrash) run.restoreTunnel = true
                    tunnels.stop(id)
                    continue
                }
                val code = run.process.exitValue()
                log(id, "Process exited ($code)")
                runs.remove(id)
                registry.release(id, run.port)
                completeRun(id, run, code, now, run.exitedAt ?: now)
            } else if (run.stopping) {
                if (run.waitingForTunnel) {
                    if (!tunnels.active(id)) stopProcess(run)
                }
            } else {
                if (states[id] == ServerState.STARTING && now - run.started > run.startupTimeout) {
                    run.failure = "START_TIMEOUT"
                    requestStop(id, run)
                    continue
                }
                if (now >= run.nextProbe && (run.health.enabled || states[id] == ServerState.STARTING)) {
                    probe(id, run, now)
                }
                if (run.healthySince?.let { now - it >= run.policy.resetAfterHealthyMs } == true) {
                    restartBudgets.remove(id)
                }
            }
        }
        packages.tick()
        terminal.tick(now)
        tickFileRestarts(now)
        tickBulk(now)
        monitoring.tick(now, runs.isNotEmpty() || tunnels.activeCount() > 0 || packages.activeCount() > 0 || terminal.activeCount() > 0 || git.activeCount() > 0 || media.count() > 0) {
            val targets = runs.map { (id, run) ->
                ProcessTarget(run.observed, id, states[id].name, run.probeResult?.elapsedMs?.takeIf { run.probeResult?.error == null },
                    run.healthObservedAt?.let { now - it })
            } + tunnels.monitoringTargets() + packages.monitoringTargets()
            val names = targets.map { it.owned.project }.distinct().associateWith { id ->
                runCatching { config(id).optString("name", id) }.getOrDefault(id)
            }
            targets.map { it.copy(name = names.getValue(it.owned.project)) } + terminal.targets() + git.targets() + media.targets()
        }
    }

    private fun resourceAction(reading: ProcessReading, policy: ResourcePolicy, action: PolicyAction, type: String,
                               complete: (Boolean) -> Unit) {
        work.execute {
            val id = reading.target.owned.project
            val run = runs[id]
            val now = SystemClock.elapsedRealtime()
            val expected = reading.identity
            val fresh = now - reading.elapsed in 0..5000
            val applied = if (run == null || expected == null || run.observed !== reading.target.owned ||
                !run.process.isAlive || run.stopping || !fresh || monitoring.settings.mode == SamplingMode.DISABLED ||
                packages.reserved(id) || monitoring.policy(id) != policy) false else {
                val parent = ProcReader.stat(expected.launcher.pid)
                val child = ProcReader.stat(expected.child.pid)
                if (parent == null || child == null || !expected.matches(parent, child)) false else {
                    val restart = action == PolicyAction.RESTART_SERVER
                    val budget = resourceRestarts.getOrPut(id) { ArrayDeque() }
                    while (budget.firstOrNull()?.let { now - it >= 30 * 60_000L } == true) budget.removeFirst()
                    if (restart && budget.size >= policy.maximumRestarts) false else {
                        if (restart) budget.addLast(now)
                        run.resourceReason = type
                        history.setIntent(ServerIntentRow(id, restart))
                        requestStop(id, run, restart)
                        true
                    }
                }
            }
            complete(applied)
        }
    }

    internal fun gitCommand(method: String, args: Map<*, *>, complete: (Result<Any?>) -> Unit) =
        git.request(method, args, complete)

    internal fun allowTunnelChange(id: String) {
        require(!git.mutating(id)) { "GIT_OPERATION_BUSY: Wait for Source Control to finish." }
    }

    fun fileJob(id: String) = fileCommands.jobStatus(id)
    fun cancelFileJob(id: String) = fileCommands.cancel(id)
    fun fileError(error: Exception) = fileCommands.code(error)

    fun fileCommand(method: String, id: String, args: Map<*, *>, complete: (Result<Any?>) -> Unit) {
        val projectConfig = config(id)
        if (method == "files.settings" || method == "files.watch.start" || method == "files.watch.stop") {
            val mode = when (method) {
                "files.watch.start" -> "WATCH_PROJECT"
                "files.watch.stop" -> "DISABLED"
                else -> args["restartMode"] as? String
            }
            val versions = (args["versionCount"] as? Number)?.toInt()?.coerceIn(5, 100)
            val trashMiB = (args["trashMiB"] as? Number)?.toInt()?.coerceIn(32, 256)
            if (versions != null) projectConfig.put("fileVersionCount", versions)
            if (trashMiB != null) projectConfig.put("fileTrashMiB", trashMiB)
            if (mode != null) {
                if (mode !in setOf("DISABLED", "ON_SAVE", "WATCH_PROJECT")) fail("FILE_OPERATION_FAILED", "Invalid restart mode.")
                projectConfig.put("fileRestartMode", mode)
                fileRestarts.remove(id)
                watches.remove(id)
            }
            if (mode != null || versions != null || trashMiB != null) db.put(ProjectRow(id, projectConfig.toString()))
            complete(Result.success(mapOf("restartMode" to projectConfig.optString("fileRestartMode", "DISABLED"),
                "versionCount" to projectConfig.optInt("fileVersionCount", 100),
                "trashMiB" to projectConfig.optInt("fileTrashMiB", 256),
                "watchSuspended" to (watches[id]?.suspended == true), "reason" to fileRestartReasons[id])))
            return
        }
        val writes = fileCommands.sourceMutation(method)
        if (writes && (packages.uses(id) || terminal.mutationActive(id) || git.mutating(id)))
            fail("FILE_BUSY", "Wait for dependency installation to finish.")
        if (fileUses.values.sum() >= 32) fail("FILE_BUSY", "Too many pending file operations.")
        fileUses[id] = (fileUses[id] ?: 0) + 1
        if (writes) fileWrites[id] = (fileWrites[id] ?: 0) + 1
        val files = ProjectFiles(source(id), folder(id), projectConfig.optInt("fileVersionCount", 100).coerceIn(5, 100),
            projectConfig.optLong("fileTrashMiB", 256).coerceIn(32, 256) * 1024 * 1024)
        fileWorker.execute {
            val outcome = runCatching { fileCommands.run(method, id, files, args, projectConfig) }
            work.execute {
                releaseFileUse(fileUses, id)
                if (writes) releaseFileUse(fileWrites, id)
                val reconciled = runCatching {
                    if (outcome.isSuccess && (writes || method.startsWith("editor.") || files.changed.isNotEmpty())) monitoring.invalidateStorage()
                    if (files.changed.isNotEmpty()) reconcileSourceChange(id, files.changed)
                    val saved = outcome.isSuccess && method == "files.writeText"
                    if (saved && args["restartAfterSave"] == true)
                        scheduleFileRestart(id, "Save and restart", 0)
                    else if (saved && files.changed.isNotEmpty() && config(id).optString("fileRestartMode") == "ON_SAVE")
                        scheduleFileRestart(id, "Source saved", 750)
                }
                if (reconciled.isFailure && outcome.isSuccess)
                    events.emit("file.warning", id, payload = mapOf("message" to "Source committed. Refresh dependencies and restart manually if required."))
                complete(outcome)
            }
        }
    }

    private fun releaseFileUse(counts: MutableMap<String, Int>, id: String) {
        val left = (counts[id] ?: 1) - 1
        if (left == 0) counts.remove(id) else counts[id] = left
    }

    private fun reconcileSourceChange(id: String, paths: Set<String>) {
        val cfg = config(id)
        val working = if (cfg.optString("launchMode") == "NPM_SCRIPT" || cfg.optBoolean("managedGitImport")) cfg.optString("workingDirectory", ".") else "."
        val inputs = setOf("package.json", "package-lock.json", "npm-shrinkwrap.json", ".npmrc").map {
            if (working == ".") it else "$working/$it"
        }
        val affectsLaunch = paths.any { changed -> inputs.any { it == changed || it.startsWith("$changed/") } }
        if (affectsLaunch || paths.any { it in PackageManifest.inputs })
            events.emit("package.manifestChanged", id, payload = mapOf("paths" to paths.toList()))
        if (affectsLaunch) {
            dependencies.invalidate(id)
            events.emit("dependency.invalidated", id, payload = mapOf("status" to runCatching { dependency(id).status }.getOrDefault("STALE")))
        }
    }

    private fun scheduleFileRestart(id: String, reason: String, delay: Long) {
        if (runs[id]?.let { !it.stopping && it.process.isAlive } == true)
            fileRestarts[id] = (SystemClock.elapsedRealtime() + delay) to reason
    }

    private fun tickFileRestarts(now: Long) {
        for ((id, pending) in fileRestarts.toMap()) {
            if (now < pending.first || id in fileWrites) continue
            fileRestarts.remove(id)
            if (runs[id]?.let { !it.stopping && it.process.isAlive } != true) continue
            runCatching {
                LaunchConfig(source(id), config(id))
                require(dependency(id).status in setOf("READY", "NOT_REQUIRED")) { "Install dependencies before restarting." }
                fileRestartReasons[id] = pending.second
                stop(id, true)
                events.emit("file.restart", id, payload = mapOf("reason" to pending.second))
            }.onFailure {
                fileRestartReasons[id] = it.message ?: "Restart could not be scheduled."
                events.emit("file.warning", id, payload = mapOf("message" to fileRestartReasons[id]))
            }
        }
        watches.keys.retainAll(runs.keys + retries.keys)
        for ((id, run) in runs) {
            if (run.stopping || states[id] != ServerState.RUNNING || id in fileWrites) continue
            if (config(id).optString("fileRestartMode") != "WATCH_PROJECT") continue
            val watch = watches.getOrPut(id) { Watch() }
            if (watch.pending || watch.suspended || now < watch.next) continue
            watch.pending = true
            watch.next = now + 1500
            fileUses[id] = (fileUses[id] ?: 0) + 1
            watchWorker.execute {
                val snapshot = runCatching { SourceWatch.snapshot(source(id), folder(id)) }
                work.execute watchResult@{
                    releaseFileUse(fileUses, id)
                    watch.pending = false
                    if (watches[id] !== watch) return@watchResult
                    val next = snapshot.getOrNull()
                    val previous = watch.snapshot
                    watch.snapshot = next
                    if (next == null) {
                        watch.suspended = true
                        fileRestartReasons[id] = "Project watching unavailable. Restart manually."
                        events.emit("file.warning", id, payload = mapOf("message" to fileRestartReasons[id]))
                    } else if (previous != null && previous != next) {
                        val changed = (previous.keys + next.keys).filterTo(hashSetOf()) { previous[it] != next[it] }
                        reconcileSourceChange(id, changed)
                        events.emit("file.modified", id, payload = mapOf("paths" to changed.take(100), "truncated" to (changed.size > 100)))
                        if (watch.lastRestart?.let { now - it < 30000 } == true) {
                            watch.suspended = true
                            fileRestartReasons[id] = "Project watching paused after repeated changes. Restart manually."
                            events.emit("file.warning", id, payload = mapOf("message" to fileRestartReasons[id]))
                        } else {
                            watch.lastRestart = now
                            scheduleFileRestart(id, "Watched source changed", 750)
                        }
                    }
                }
            }
        }
    }

    fun bulkStatus(id: String) = bulk.status(id)

    fun bootProjects() = db.all().filter { row ->
        val cfg = JSONObject(row.configuration)
        cfg.optBoolean("autoStartOnBoot") && cfg.optBoolean("enabled", true)
    }

    fun startBulk(action: BulkOperations.Action, selection: List<String>? = null): Map<String, Any?> {
        val now = SystemClock.elapsedRealtime()
        val boot = action == BulkOperations.Action.RESTORE
        val entries = if (boot) bootProjects().map { row ->
            val cfg = JSONObject(row.configuration)
            BulkOperations.Item(row.id, now + cfg.optInt("startupDelaySeconds", 15) * 1000L, cfg.optBoolean("restoreTunnel"))
        }.sortedBy { it.notBefore } else {
            (selection ?: db.all().map { it.id }).distinct().map { id ->
                config(id)
                BulkOperations.Item(id, now)
            }
        }
        require(entries.size <= 2000) { "INVALID_CONFIG: Select up to 2000 projects" }
        if (action == BulkOperations.Action.STOP) bulk.cancelStarts()
        // Stop all also has a direct notification path, including a cancel of any in-flight bulk start.
        return bulk.create(action, entries, boot).snapshot()
    }

    private fun tickBulk(now: Long) {
        for (job in bulk.active()) {
            var changed = false
            for ((id, active) in job.active.toMap()) {
                val run = runs[id]
                val state = states[id]
                val result = when {
                    job.action == BulkOperations.Action.STOP && !busy(id) && !tunnels.active(id) ->
                        BulkOperations.Result("SUCCEEDED")
                    job.action != BulkOperations.Action.STOP && state == ServerState.RUNNING &&
                        run?.generation != active.previousGeneration -> BulkOperations.Result("SUCCEEDED")
                    state == ServerState.FAILED && job.action != BulkOperations.Action.STOP -> BulkOperations.Result("FAILED", errors[id])
                    state == ServerState.STOPPED && job.action != BulkOperations.Action.STOP && !busy(id) ->
                        BulkOperations.Result("SKIPPED", "Start cancelled")
                    now > active.expires -> BulkOperations.Result("FAILED", "Operation timed out")
                    else -> null
                }
                if (result != null) {
                    job.results[id] = result
                    job.active.remove(id)
                    changed = true
                }
            }
            val count = minOf(32, job.pending.size)
            repeat(count) {
                val item = job.pending.firstOrNull() ?: return@repeat
                if (now < item.notBefore || job.serial && job.active.isNotEmpty()) return@repeat
                job.pending.removeFirst()
                val run = runs[item.id]
                val state = states[item.id]
                val stopping = job.action == BulkOperations.Action.STOP
                val restarting = job.action == BulkOperations.Action.RESTART
                val result = runCatching {
                    val cfg = config(item.id)
                    when {
                        stopping && run == null && item.id !in retries && !tunnels.active(item.id) ->
                            BulkOperations.Result("SKIPPED", "Already stopped")
                        stopping -> { stop(item.id); null }
                        !cfg.optBoolean("enabled", true) -> BulkOperations.Result("SKIPPED", "Project is disabled")
                        packages.reserved(item.id) -> BulkOperations.Result("SKIPPED", "Dependency installation is active")
                        !restarting && (state == ServerState.RUNNING || state == ServerState.UNHEALTHY ||
                            state == ServerState.STARTING || state == ServerState.RESTARTING) ->
                            BulkOperations.Result("SKIPPED", "Server is already active")
                        restarting -> { stop(item.id, true); null }
                        else -> {
                            start(item.id)
                            if (item.restoreTunnel) runs[item.id]?.restoreTunnel = true
                            null
                        }
                    }
                }.getOrElse {
                    BulkOperations.Result(if (it.message?.startsWith("CONCURRENCY_LIMIT:") == true) "SKIPPED" else "FAILED", it.message)
                }
                if (result == null) job.active[item.id] = BulkOperations.Active(item, if (restarting) run?.generation else null, now + 300000)
                else job.results[item.id] = result
                changed = true
            }
            if (changed) bulk.publish(job)
        }
    }

    fun getHealth(id: String): Map<String, Any?> {
        config(id)
        return healthSnapshot(runs[id])
    }

    fun checkHealth(id: String): Map<String, Any?> {
        config(id)
        val run = requireNotNull(runs[id]?.takeUnless { it.stopping }) { "INVALID_STATE: Server is not active" }
        probe(id, run, SystemClock.elapsedRealtime())
        return mapOf("generation" to run.generation, "pending" to true)
    }

    private fun healthSnapshot(run: Run?) = mapOf(
        "status" to when {
            run == null || !run.health.enabled -> "UNKNOWN"
            run.successCount >= run.health.successThreshold -> "HEALTHY"
            run.failureCount >= run.health.failureThreshold -> "UNHEALTHY"
            else -> "UNKNOWN"
        },
        "type" to run?.health?.type?.name, "responseMs" to run?.probeResult?.elapsedMs,
        "error" to run?.probeResult?.error, "lastSuccessAt" to run?.lastSuccess,
        "consecutiveFailures" to run?.failureCount, "consecutiveSuccesses" to run?.successCount,
        "identityVerifiedByProbe" to false,
    )

    private fun probe(id: String, run: Run, now: Long) {
        if (run.pendingProbe) return
        run.pendingProbe = true
        val startup = states[id] == ServerState.STARTING
        run.nextProbe = now + if (startup) minOf(500, run.health.intervalMs) else run.health.intervalMs
        healthWorkers.execute {
            val result = healthMonitor.probe(run.health, run.port, !run.health.enabled)
            work.execute result@{
                if (runs[id]?.generation != run.generation || run.stopping || !run.process.isAlive) return@result
                run.pendingProbe = false
                run.probeResult = result
                val observedAt = SystemClock.elapsedRealtime()
                run.healthObservedAt = observedAt
                if (result.error == null) {
                    run.successCount++
                    run.failureCount = 0
                    run.lastSuccess = System.currentTimeMillis()
                    if (run.successCount >= run.health.successThreshold && states[id] != ServerState.RUNNING) {
                        markReady(id, run, observedAt)
                    } else if (states[id] == ServerState.RUNNING && run.healthySince == null &&
                        run.successCount >= run.health.successThreshold) {
                        run.healthySince = observedAt
                    }
                } else {
                    run.successCount = 0
                    run.failureCount++
                    run.healthySince = null
                    if (!startup && observedAt - run.started >= run.health.graceMs &&
                        run.failureCount >= run.health.failureThreshold) {
                        transition(id, ServerState.UNHEALTHY)
                        if (run.health.restartOnFailure) {
                            run.failure = "HEALTH_CHECK_FAILED"
                            run.restoreTunnel = run.restoreOnCrash && tunnels.active(id)
                            requestStop(id, run)
                        }
                    }
                }
                val health = healthSnapshot(run)
                history.health(run.runId, health["status"].toString())
                events.emit("server.health", id, run.generation, health)
            }
        }
    }

    private fun markReady(id: String, run: Run, now: Long) {
        transition(id, ServerState.RUNNING)
        run.healthySince = now
        if (run.restoreTunnel) {
            run.restoreTunnel = false
            runCatching { tunnels.start(id, true) }.onFailure { log(id, "[manager] Tunnel restoration failed") }
        }
    }

    private fun completeRun(id: String, run: Run, code: Int, now: Long, exitedAt: Long) {
        val failed = run.failure != null || code != 0
        val manual = run.stopping && run.failure == null
        run.observed.telemetry?.let { path ->
            path.delete()
            File(path.path + ".sample").delete()
            File(path.path + ".active").delete()
        }
        val reason = run.resourceReason ?: run.failure ?: if (manual) {
            if (run.restart) "manual_restart" else "manual_stop"
        } else "unexpected_exit"
        history.finish(run.runId, System.currentTimeMillis() - (now - exitedAt), exitedAt - run.started, code, reason,
            if (manual || !failed) "SUCCEEDED" else "FAILED")
        history.capCompleted(id)
        events.emit("server.exited", id, run.generation, mapOf("exitCode" to code, "reason" to reason, "runId" to run.runId))
        events.emit("server.runHistory", id, run.generation, mapOf("runId" to run.runId))
        val cfg = config(id)
        val policy = RestartPolicy.read(cfg.optJSONObject("restartPolicy"))
        val eligible = !manual && cfg.optBoolean("enabled", true) && policy.permits(failed)
        val attempt = if (eligible) restartBudgets.getOrPut(id, ::RestartBudget).next(now, policy) else null
        if (run.restart || attempt != null) {
            retries[id] = Retry(now + (attempt?.delayMs ?: 0), attempt?.number ?: 0, reason, run.restoreTunnel)
            transition(id, ServerState.RESTARTING)
            events.emit("server.restarting", id, run.generation, mapOf("reason" to reason, "retryAttempt" to attempt?.number,
                "nextRetryMs" to maxOf(0L, retries.getValue(id).due - now)))
            return
        }
        history.setIntent(ServerIntentRow(id, false))
        transition(id, if (manual) ServerState.STOPPED else ServerState.FAILED)
        if (!manual) errors[id] = if (eligible) "RESTART_LIMIT: Recovery budget exhausted"
            else run.failure ?: "Process exited with code $code"
    }

    companion object {
        @Volatile private var instance: Manager? = null
        fun get(context: Context): Manager = instance ?: synchronized(this) {
            instance ?: Manager(context.applicationContext).also { instance = it }
        }
    }
}
