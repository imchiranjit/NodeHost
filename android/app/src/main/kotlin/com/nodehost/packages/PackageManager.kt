package com.nodehost.packages

import android.content.Context
import android.os.SystemClock
import com.nodehost.monitoring.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import com.nodehost.DependencyManager
import com.nodehost.EventStream
import com.nodehost.LogManager
import com.nodehost.RuntimeManager
import com.nodehost.Store
import com.nodehost.toMap
import com.nodehost.files.ProjectPathResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors

internal class PackageManager(
    context: Context, base: File, runtime: RuntimeManager, private val store: Store,
    private val events: EventStream, private val logs: LogManager, private val dependencies: DependencyManager,
    private val registry: RegistryConfiguration, private val storageChanged: () -> Unit, private val onSupervisor: (() -> Unit) -> Unit,
) {
    private val observed = ConcurrentHashMap<String, MonitoredProcess>()
    private val generations = AtomicLong(System.currentTimeMillis() * 1000)
    fun monitoringTargets() = observed.values.filter { it.process.isAlive }.map { ProcessTarget(it, it.project, "RUNNING") }

    private val dao = store.packages()
    private val commands = NpmCommandExecutor(context, runtime, base)
    private val queries = PackageQueries(commands, registry)
    private val jobs = mutableMapOf<String, Job>()
    private val reads = mutableMapOf<String, Int>()
    private val searches = mutableMapOf<String, RegistryQuery>()
    private var applicationRegistryWrite = false
    private val worker = Executors.newFixedThreadPool(4)
    private val queryWorker = Executors.newFixedThreadPool(4)

    private class Job(
        val project: String, val root: File, val folder: File, val request: OperationRequest,
        val waitForStop: () -> Boolean, val restart: () -> Unit, val legacy: Boolean,
    ) {
        val id = UUID.randomUUID().toString()
        val started = System.currentTimeMillis()
        val token = NpmCancellation()
        var running = false
        var snapshot: Map<String, Any?> = mapOf("jobId" to id, "projectId" to project,
            "operation" to request.action.name, "packages" to request.specs.map { spec ->
                mapOf("name" to spec.name, "version" to spec.version, "category" to spec.type.name)
            }, "startedAt" to started, "state" to "QUEUED")
    }

    fun reconcile() {
        for (row in dao.interrupted()) {
            val snapshot = JSONObject(row.record).toMap() + mapOf("state" to "CANCELLED", "completedAt" to System.currentTimeMillis(),
                "errorCode" to "PACKAGE_OPERATION_CANCELLED", "message" to "Android ended the supervisor before the operation finished.")
            dao.put(row.copy(state = "CANCELLED", record = JSONObject(snapshot).toString()))
        }
    }

    fun activeCount() = jobs.size
    fun hasQueries() = reads.isNotEmpty()
    fun activeMutations() = jobs.values.count { it.request.action.mutates }
    fun reserved(project: String) = jobs.values.any { it.project == project && it.request.action.mutates }
    fun uses(project: String) = reserved(project) || reads.containsKey(project) || jobs.values.any { it.project == project }

    fun begin(project: String, root: File, folder: File, request: OperationRequest,
              waiting: Boolean, waitForStop: () -> Boolean, restart: () -> Unit, legacy: Boolean): Map<String, Any?> {
        if (uses(project) || applicationRegistryWrite) packageError("PACKAGE_OPERATION_BUSY", "Wait for the current package request to finish.")
        if (jobs.size >= 8) packageError("PACKAGE_OPERATION_BUSY", "Too many active package operations.")
        if (request.network == NetworkMode.OFFLINE && request.scripts)
            packageError("TRUST_REQUIRED", "Offline operations require lifecycle scripts to remain disabled.")
        if (request.scripts && (request.action !in setOf(PackageAction.INSTALL, PackageAction.INSTALL_ALL, PackageAction.CLEAN_INSTALL,
                PackageAction.UPDATE, PackageAction.DEDUPE) || dao.setting(project, "lifecycle")?.value != "trusted"))
            packageError("TRUST_REQUIRED", "Enable lifecycle scripts explicitly for this trusted project.")
        if (request.action == PackageAction.AUDIT && registry.route(project, "").endpoint.url != request.auditRegistry)
            packageError("PACKAGE_AUDIT_UNAVAILABLE", "Confirm the current default registry before sending dependency information.")
        val job = Job(project, root, folder, request, waitForStop, restart, legacy)
        if (waiting) job.snapshot = job.snapshot + ("state" to "WAITING_FOR_SERVER_STOP")
        persist(job)
        jobs[job.id] = job
        events.emit("package.jobStarted", project, payload = job.snapshot)
        return job.snapshot
    }

    fun tick() {
        for (job in jobs.values.toList()) {
            if (job.running) continue
            if (job.token.isCancelled()) {
                finish(job, emptyMap(), PackageFailure("PACKAGE_OPERATION_CANCELLED", "The package operation was cancelled."))
                continue
            }
            if (job.waitForStop()) continue
            job.running = true
            stage(job, "VALIDATING")
            worker.execute { execute(job) }
        }
    }

    fun cancel(project: String, id: String?): Boolean {
        val job = jobs.values.firstOrNull { it.project == project && (id == null || it.id == id) } ?: return false
        job.token.cancel()
        stage(job, "CANCELLING")
        return true
    }

    fun cancelAll() {
        jobs.values.toList().forEach { cancel(it.project, it.id) }
    }

    private fun stage(job: Job, state: String) {
        if (job.token.isCancelled() && state != "CANCELLING") return
        job.snapshot = job.snapshot + ("state" to state)
        persist(job)
        events.emit("package.jobProgress", job.project, payload = job.snapshot)
        if (job.legacy) events.emit("job.progress", job.project, payload = mapOf("jobId" to job.id, "state" to "INSTALLING"))
    }

    private fun persist(job: Job) {
        dao.put(PackageHistoryRow(job.id, job.project, job.started, job.snapshot.getValue("state").toString(),
            JSONObject(job.snapshot).toString()))
    }

    private fun execute(job: Job) {
        val request = job.request
        val cacheAction = request.action in setOf(PackageAction.CACHE_VERIFY, PackageAction.CACHE_CLEAR)
        var mutationStarted = false
        var before: Map<String, String?>? = null
        var after: Map<String, String?>? = null
        var fingerprintBefore: String? = null
        var fingerprintAfter: String? = null
        var exit: Int? = null
        var result: Map<String, Any?> = emptyMap()
        var recovered = false
        val failure = runCatching {
            job.token.check()
            val manifest = if (cacheAction) null else PackageManifest(job.root).also {
                if (request.action != PackageAction.RESTORE) it.checkNpm(request.action.mutates)
            }
            val routes = if (cacheAction) emptyList() else registry.routes(job.project)
            if (manifest != null && request.action.mutates) {
                val specs = request.specs
                if (request.action in setOf(PackageAction.UPDATE, PackageAction.UNINSTALL) &&
                    specs.any { spec -> manifest.declared.none { it.name == spec.name } })
                    packageError("PACKAGE_SPEC_INVALID", "Select direct dependencies declared in package.json.")
                if (request.action == PackageAction.CLEAN_INSTALL) {
                    if (manifest.lock == null) packageError("PACKAGE_MANIFEST_INVALID", "Clean install requires a valid package lockfile.")
                }
                if (request.action != PackageAction.RESTORE) {
                    queries.inspect(job.root, job.folder, JSONObject().put("specs", JSONArray(
                        manifest.declared.map { mapOf("name" to it.name, "version" to it.range) } +
                            specs.map { mapOf("name" to it.name, "version" to it.version) })), job.token)
                    if (request.action == PackageAction.UPDATE) {
                        val selected = specs.mapTo(hashSetOf()) { it.name }
                        val constraints = manifest.declared.filter { it.name in selected }.map { entry ->
                            mapOf("current" to (manifest.installedVersion(entry.name) ?: manifest.lockedVersion(entry.name)),
                                "range" to entry.range)
                        }
                        val compatible = queries.inspect(job.root, job.folder,
                            JSONObject().put("constraints", JSONArray(constraints)), job.token).optJSONArray("sameMajorRanges")
                        if (compatible == null || (0 until compatible.length()).any { !compatible.optBoolean(it) })
                            packageError("PACKAGE_MAJOR_CONFIRMATION_REQUIRED", "A selected range cannot guarantee a same-major update. Choose the exact target version and confirm it separately.")
                    }
                    if (request.action == PackageAction.INSTALL && !request.warningsAccepted) {
                        for (spec in specs) {
                            job.token.check()
                            val warning = if (request.network == NetworkMode.ONLINE) {
                                val details = queries.metadata(job.project, job.root, job.folder,
                                    mapOf("name" to spec.name, "version" to spec.version), false)
                                (details["warnings"] as? List<*>)?.firstOrNull { it in warningStates }
                            } else if (spec.version?.substringBefore('+')?.contains('-') == true) "PRERELEASE" else null
                            if (warning != null) packageError(if (warning == "ENGINE_MISMATCH") "PACKAGE_ENGINE_MISMATCH"
                                else "PACKAGE_COMPATIBILITY_CONFIRMATION_REQUIRED",
                                "Review and confirm ${spec.name}'s ${warning.toString().lowercase().replace('_', ' ')} warning.")
                        }
                    }
                }
                before = manifest.hashes()
                fingerprintBefore = store.dependencies().get(job.project)?.fingerprint
                manifest.backup(job.folder, job.id)
                job.token.check()
                if (manifest.hashes() != before) packageError("PACKAGE_MANIFEST_CONFLICT", "The manifest changed during validation. Refresh the plan and retry.")
                dependencies.begin(job.project, job.id)
                mutationStarted = true
            }
            onSupervisor { if (jobs[job.id] == job) stage(job, "RUNNING") }
            val audit = request.action == PackageAction.AUDIT
            if (request.action == PackageAction.RESTORE) {
                val restore = dao.history(job.project, requireNotNull(request.recoveryId))
                    ?: packageError("PACKAGE_RECOVERY_UNAVAILABLE", "The selected operation no longer has a recovery copy.")
                val expected = JSONObject(restore.record).optJSONObject("manifestAfter")
                if (expected == null || expected.toMap() != before)
                    packageError("PACKAGE_MANIFEST_CONFLICT", "The manifests changed since that operation. Review them in Files before restoring.")
                requireNotNull(manifest).restore(File(job.folder, "package-recovery/${request.recoveryId}"))
                recovered = true
            } else {
                val npm = commands.run(job.root, job.folder, routes, request.arguments(), job.token, request.network,
                    request.timeout, scripts = request.scripts, json = audit, audit = audit,
                    onLog = { stream, line -> logs.append(job.project, stream, line, job.id) }, exit = { exit = it },
                    observe = { child ->
                        if (child == null) { observed.remove(job.id); null }
                        else MonitoredProcess(job.project, generations.incrementAndGet(), ProcessRole.NPM_INSTALL,
                            child, SystemClock.elapsedRealtime(), job.id).also { observed[job.id] = it }
                    })
                if (audit) {
                    val report = PackageInspection.audit(npm).toMutableMap()
                    if (report["status"] == "UNAVAILABLE" && request.auditRegistry != RegistryUrl.PUBLIC &&
                        npm.json()?.optJSONObject("error")?.optString("code") in setOf("E404", "E405", "E501")) {
                        report["status"] = "PRIVATE_UNSUPPORTED"
                        report["message"] = "The selected registry reports that its audit endpoint is unsupported."
                    }
                    val installed = requireNotNull(manifest)
                    val findings = (report["findings"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
                    var budget = 400 * 1024
                    val retained = findings.mapNotNull { finding ->
                        val paths = (finding["nodes"] as? List<*>).orEmpty().filterIsInstance<String>()
                        val versions = paths.mapNotNull(installed::versionAt).distinct()
                        val entry = finding + ("installed" to versions.takeIf { it.isNotEmpty() }?.joinToString(", "))
                        budget -= JSONObject(entry).toString().toByteArray().size
                        entry.takeIf { budget >= 0 }
                    }
                    report["findings"] = retained
                    if (retained.size < findings.size) report["truncated"] = true
                    dao.put(PackageSettingRow(job.project, "audit", JSONObject(report).toString()))
                    result = report
                } else {
                    npm.assertSuccess()
                    if (request.action == PackageAction.CACHE_VERIFY || request.action == PackageAction.CACHE_CLEAR) {
                        if (request.action == PackageAction.CACHE_VERIFY)
                            dao.put(PackageSettingRow(job.project, "cacheVerifiedAt", System.currentTimeMillis().toString()))
                        dao.put(PackageSettingRow(job.project, "cacheStatus",
                            if (request.action == PackageAction.CACHE_CLEAR) "cleared" else "verified"))
                        result = cacheInfo(job.project, job.folder)
                    }
                }
            }
            if (mutationStarted && !recovered) {
                onSupervisor { if (jobs[job.id] == job) stage(job, "VERIFYING") }
                val verified = PackageManifest(job.root)
                val tree = queries.npmTree(job.root, job.folder, job.token)
                val direct = request.specs.mapTo(hashSetOf()) { it.name }
                val problems = verified.declared.filter {
                    it.type != DependencyType.OPTIONAL &&
                        !(it.type == DependencyType.PEER && verified.manifest.optJSONObject("peerDependenciesMeta")
                            ?.optJSONObject(it.name)?.optBoolean("optional") == true) &&
                        (verified.installedVersion(it.name) == null ||
                            tree.optJSONObject("dependencies")?.optJSONObject(it.name)?.has("invalid") == true)
                }
                val invalidTree = tree.optJSONArray("problems").strings(100).any {
                    it.startsWith("missing:") || it.startsWith("invalid:")
                }
                if (problems.isNotEmpty() || invalidTree || (request.action == PackageAction.UNINSTALL && verified.declared.any { it.name in direct }) ||
                    (request.action == PackageAction.INSTALL && request.specs.any { spec -> verified.declared.none {
                        it.name == spec.name && it.type == spec.type
                    } })) packageError("PACKAGE_DEPENDENCY_CONFLICT", "npm exited successfully, but the manifest and installed modules did not pass verification.")
                fingerprintAfter = dependencies.fingerprint(job.root, projectId = job.project)
            }
            job.token.check()
        }.exceptionOrNull()
        if (mutationStarted) {
            after = runCatching { PackageManifest(job.root).hashes() }.getOrNull()
            val completed = failure == null && !job.token.isCancelled()
            if (completed && recovered) dependencies.invalidate(job.project)
            else dependencies.finish(job.project, job.id, job.root, if (completed) 0 else exit?.takeUnless { it == 0 },
                job.token.isCancelled(), fingerprintAfter.takeIf { completed })
        }
        val details = mapOf("exitCode" to exit, "manifestBefore" to before, "manifestAfter" to after,
            "changedPaths" to (before?.keys.orEmpty().filter { after == null || before?.get(it) != after?.get(it) }),
            "fingerprintBefore" to fingerprintBefore, "fingerprintAfter" to fingerprintAfter.takeIf { failure == null },
            "recoveryAvailable" to (mutationStarted && after != null),
            "result" to result)
        onSupervisor { finish(job, details, failure) }
    }

    private fun finish(job: Job, details: Map<String, Any?>, error: Throwable?) {
        val cancelled = job.token.isCancelled()
        if (job.legacy && store.dependencies().get(job.project)?.status == "INSTALLING") {
            dependencies.finish(job.project, job.id, job.root, null, cancelled)
        }
        if (job.request.action.mutates) {
            val row = store.dependencies().get(job.project)
            events.emit("dependency.state", job.project, payload = mapOf("status" to row?.status,
                "fingerprint" to row?.fingerprint, "jobId" to row?.jobId, "error" to row?.error))
        }
        val failure = when {
            cancelled -> PackageFailure("PACKAGE_OPERATION_CANCELLED", "The package operation was cancelled.")
            error is PackageFailure -> error
            error != null -> PackageFailure("PACKAGE_OPERATION_FAILED", "The operation could not finish. Check project storage and runtime integrity.")
            else -> null
        }
        val state = if (cancelled) "CANCELLED" else if (failure != null) "FAILED" else "COMPLETED"
        val now = System.currentTimeMillis()
        job.snapshot = job.snapshot + details + mapOf("state" to state, "completedAt" to now,
            "durationMs" to (now - job.started), "errorCode" to failure?.code, "message" to failure?.message)
        // Audit details are saved separately; keep history and events bounded.
        if (job.request.action == PackageAction.AUDIT) job.snapshot = job.snapshot +
            ("result" to (details["result"] as? Map<*, *>)?.filterKeys { it in setOf("status", "checkedAt", "counts", "message") })
        persist(job)
        dao.cap(job.project)
        jobs.remove(job.id)
        storageChanged()
        val compact = job.snapshot.filterKeys { it !in setOf("manifestBefore", "manifestAfter", "result", "packages") }
        if (job.request.action.mutates) {
            val changed = details["changedPaths"] as? List<*>
            if (!changed.isNullOrEmpty()) {
                val payload = mapOf("paths" to changed, "jobId" to job.id)
                events.emit("package.manifestChanged", job.project, payload = payload)
                events.emit("file.modified", job.project, payload = payload)
            }
            events.emit("package.dependenciesChanged", job.project, payload = compact)
            if (state == "COMPLETED") {
                val event = when (job.request.action) {
                    PackageAction.INSTALL -> "package.installed"
                    PackageAction.UNINSTALL -> "package.removed"
                    PackageAction.UPDATE -> "package.updated"
                    else -> null
                }
                event?.let { events.emit(it, job.project, payload = compact) }
            }
        }
        if (job.request.action == PackageAction.AUDIT && state == "COMPLETED")
            events.emit("package.auditCompleted", job.project, payload = compact)
        if (job.request.action in setOf(PackageAction.CACHE_VERIFY, PackageAction.CACHE_CLEAR) && state == "COMPLETED")
            events.emit("package.cacheChanged", job.project, payload = compact)
        if (job.legacy) events.emit("job.finished", job.project, payload = compact)
        events.emit(if (state == "FAILED") "package.jobFailed" else "package.jobFinished", job.project, payload = compact)
        if (state == "COMPLETED" && job.request.restart && job.request.action.mutates && job.request.action != PackageAction.RESTORE) {
            runCatching(job.restart).onFailure {
                logs.append(job.project, "manager", "Dependencies changed. The server could not restart. Open Project details to start it.", job.id)
            }
        }
    }

    fun local(project: String, method: String, args: Map<*, *>): Any? = when (method) {
        "job.status", "historyDetails" -> {
            val id = args["jobId"] as? String ?: packageError("PACKAGE_SPEC_INVALID", "Enter a job ID.")
            val record = jobs[id]?.takeIf { it.project == project }?.snapshot ?: dao.history(project, id)?.let {
                JSONObject(it.record).toMap()
            }
            record?.let { if (method == "historyDetails") it + ("logs" to logs.read(project, run = id)) else it }
        }
        "job.cancel" -> cancel(project, args["jobId"] as? String ?: packageError("PACKAGE_SPEC_INVALID", "Enter a job ID."))
        "job.active" -> jobs.values.filter { it.project == project }.map { it.snapshot }
        "history" -> dao.history(project).map { JSONObject(it.record).toMap() }.filter {
            args["operation"] == null || args["operation"] == it["operation"]
        }
        "search.cancel" -> {
            searches.remove(project)?.cancel()
            true
        }
        "recent" -> mapOf("searches" to registry.recent(project, "search"), "viewed" to registry.recent(project, "viewed"))
        "audit.status" -> dao.setting(project, "audit")?.value?.let { JSONObject(it).toMap() } ?: mapOf("status" to "NOT_PERFORMED")
        else -> packageError("PACKAGE_SPEC_INVALID", "Unknown package operation.")
    }

    fun query(project: String, root: File, folder: File, method: String, args: Map<*, *>, complete: (Result<Any?>) -> Unit) {
        val edit = method in registryWrites
        val npmRead = method in setOf("listInstalled", "dependencyTree", "explain", "listOutdated", "cache.info")
        val globalEdit = edit && args.bool("applicationDefault")
        if (applicationRegistryWrite || edit && (uses(project) || globalEdit && (jobs.isNotEmpty() || reads.isNotEmpty())) ||
            npmRead && (reserved(project) || jobs.values.any { it.project == project && it.request.action in cacheActions }))
            packageError("PACKAGE_OPERATION_BUSY", "Wait for the active package operation to finish.")
        if (reads.values.sum() >= 12) packageError("PACKAGE_OPERATION_BUSY", "Too many outstanding package queries.")
        val request = if (method == "search") RegistryQuery().also { searches.put(project, it)?.cancel() } else null
        reads[project] = (reads[project] ?: 0) + 1
        if (globalEdit) applicationRegistryWrite = true
        queryWorker.execute {
            val outcome = runCatching<Any?> {
                when (method) {
                    "search" -> queries.search(project, args, requireNotNull(request))
                    "metadata", "versions", "compatibility" -> queries.metadata(project, root, folder, args, method == "metadata")
                    "listInstalled", "dependencyTree" -> {
                        val manifest = PackageManifest(root)
                        manifest.checkNpm(false)
                        val npm = queries.npmTree(root, folder)
                        if (method == "listInstalled") PackageInspection.installed(manifest, npm)
                        else PackageInspection.tree(npm) + ("workspaces" to manifest.workspace)
                    }
                    "listOutdated" -> queries.outdated(project, root, folder)
                    "explain" -> queries.explain(root, folder, args["name"])
                    "cache.info" -> cacheInfo(project, folder)
                    "registry.list" -> registry.view(project, root)
                    "registry.test" -> queries.test(project, args)
                    "registry.revealCredential" -> {
                        if (!args.bool("confirmed")) packageError("TRUST_REQUIRED", "Confirm token reveal.")
                        val scope = RegistryUrl.scope(args["scope"])
                        mapOf("token" to registry.route(project, scope).takeIf { it.scope == scope }?.token())
                    }
                    in registryWrites -> {
                        store.runInTransaction { registry.edit(project, method.removePrefix("registry."), args) }
                        registry.view(project, root)
                    }
                    else -> packageError("PACKAGE_SPEC_INVALID", "Unknown package query.")
                }
            }.recoverCatching { error ->
                if (error is PackageFailure) throw error
                packageError("PACKAGE_OPERATION_FAILED", "The request could not finish. Check project storage and runtime integrity.")
            }
            onSupervisor {
                if (globalEdit) applicationRegistryWrite = false
                if (searches[project] === request) searches.remove(project)
                val count = reads.getValue(project) - 1
                if (count == 0) reads.remove(project) else reads[project] = count
                if (edit && outcome.isSuccess) {
                    events.emit("package.registryChanged", if (args.bool("applicationDefault")) null else project)
                }
                complete(outcome)
            }
        }
    }

    private fun cacheInfo(project: String, folder: File): Map<String, Any?> {
        val cache = commands.cache(folder)
        var bytes = 0L
        var entries = 0
        if (cache.isDirectory) Files.walk(cache.toPath()).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext() && entries < 50000) {
                val path = iterator.next()
                entries++
                if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) bytes += Files.size(path)
            }
        }
        val state = dao.setting(project, "cacheStatus")?.value
        val verified = dao.setting(project, "cacheVerifiedAt")?.value?.toLongOrNull()
        return mapOf("location" to "Project storage / home / npm-cache", "estimatedBytes" to bytes,
            "status" to if (state == "cleared" && bytes == 0L) "CLEARED" else if (bytes == 0L) "EMPTY" else "PRESENT",
            "lastVerifiedAt" to verified, "estimateLimited" to (entries >= 50000),
            "offlineAvailability" to "UNKNOWN")
    }

    companion object {
        val actions = mapOf("install" to PackageAction.INSTALL, "uninstall" to PackageAction.UNINSTALL,
            "update" to PackageAction.UPDATE, "installAll" to PackageAction.INSTALL_ALL, "cleanInstall" to PackageAction.CLEAN_INSTALL,
            "dedupe" to PackageAction.DEDUPE, "recover" to PackageAction.RESTORE, "audit" to PackageAction.AUDIT,
            "cache.verify" to PackageAction.CACHE_VERIFY, "cache.clear" to PackageAction.CACHE_CLEAR)
        val localMethods = setOf("job.status", "job.cancel", "job.active", "history", "historyDetails",
            "search.cancel", "recent", "audit.status")
        private val cacheActions = setOf(PackageAction.CACHE_VERIFY, PackageAction.CACHE_CLEAR)
        private val registryWrites = setOf("registry.configure", "registry.remove", "registry.setCredential",
            "registry.removeCredential", "registry.lifecycle")
        private val warningStates = setOf("ENGINE_MISMATCH", "PLATFORM_MISMATCH", "DEPRECATED", "PRERELEASE",
            "POTENTIAL_NATIVE_REQUIREMENT", "LIFECYCLE_SCRIPTS")
    }
}
