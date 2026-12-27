package com.nodehost.git

import android.content.Context
import com.nodehost.EventStream
import com.nodehost.Importer
import com.nodehost.ProjectRepository
import com.nodehost.toMap
import com.nodehost.files.ProjectPathResolver
import com.nodehost.monitoring.ProcessTarget
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal interface GitProjectLifecycle {
    fun reserve(project: String, worktree: Boolean, stopAuthorized: Boolean)
    fun stopped(project: String): Boolean
    fun reconcile(project: String, before: Map<String, String>)
    fun fingerprint(project: String): Map<String, String>
    fun validate(project: String)
    fun install(project: String): String?
    fun installState(project: String, job: String): String?
    fun cancelInstall(project: String, job: String)
    fun launch(project: String)
    fun serverState(project: String): String
    fun stop(project: String)
    fun restoreTunnel(project: String)
    fun tunnelState(project: String): Map<String, Any?>
}

internal class GitManager(
    context: Context, base: File, launcher: File, private val dao: GitDao, private val projects: ProjectRepository,
    private val events: EventStream, private val supervisor: ScheduledExecutorService, private val lifecycle: GitProjectLifecycle,
) {
    private val runtime = GitRuntime(context)
    private val executor = GitExecutor(runtime, launcher, File(context.cacheDir.canonicalFile, "nodehost-git"))
    private val credentials = GitCredentials(dao)
    private val github = GitHub(credentials, events)
    private val worker = Executors.newFixedThreadPool(3)
    private val githubWorker = Executors.newSingleThreadExecutor()
    private val staging = File(base, "git-staging").apply { mkdirs() }
    private val jobs = linkedMapOf<String, Job>()
    private val recent = LinkedHashMap<String, Map<String, Any?>>()
    private val reading = mutableSetOf<String>()
    private var apiRequests = 0
    private var recovered = false

    private data class Job(
        val id: String, val method: String, val project: String?, val name: String?, val worktree: Boolean,
        val start: Long = System.currentTimeMillis(), val control: GitJobControl = GitJobControl(),
        var state: String = "QUEUED", var step: String? = null, var previous: String? = null, var head: String? = null,
        var exit: Int? = null, var result: Any? = null, var failure: GitFailure? = null, var finished: Long? = null,
        var installJob: String? = null, var packageJob: String? = null, var launched: Boolean = false, val steps: LinkedHashMap<String, String> = linkedMapOf(),
        val reference: String? = null,
    ) {
        fun wire(includeResult: Boolean = true): Map<String, Any?> = mapOf(
            "jobId" to id, "projectId" to project, "operation" to operation(method), "reference" to reference,
            "state" to state, "step" to step, "steps" to steps.toMap(), "startedAt" to start, "completedAt" to finished,
            "durationMs" to finished?.let { it - start }, "previous" to previous, "head" to head,
            "exitStatus" to exit, "packageJobId" to packageJob, "errorCode" to failure?.code, "message" to failure?.message,
            "result" to result.takeIf { includeResult },
        )
    }

    fun uses(project: String) = project in reading || jobs.values.any { it.project == project }
    fun mutating(project: String) = jobs.values.any { it.project == project }
    fun reserveTerminal(project: String) {
        if (mutating(project)) gitError("GIT_OPERATION_BUSY", "Wait for Source Control before opening a project terminal.")
    }
    fun activeCount() = jobs.size
    fun targets() = jobs.values.mapNotNull { job ->
        job.control.observed?.let { ProcessTarget(it, "${job.name ?: "Project"} · ${operation(job.method)}", job.state) }
    }

    fun request(method: String, args: Map<*, *>, complete: (Result<Any?>) -> Unit) {
        recover()
        val project = args["projectId"] as? String
        when (method) {
            "runtimeInfo" -> async(complete) { runtime.info() }
            "repositories" -> {
                val rows = projects.listForGit()
                async(complete) {
                    rows.filter { java.nio.file.Files.exists(File(projects.source(it.first), ".git").toPath(),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                        .map { mapOf("projectId" to it.first, "name" to it.second) }
                }
            }
            "jobs.status" -> complete(Result.success(jobStatus(args.string("jobId", 36))))
            "jobs.cancel" -> complete(Result.success(cancel(args.string("jobId", 36))))
            "jobs.list" -> complete(Result.success(jobs.values.filter { it.project == project }.map { it.wire() }))
            "operations.history" -> {
                project?.let(projects::config)
                complete(Result.success(dao.history(project).map { JSONObject(it.record).toMap() }))
            }
            "credentials.configure" -> complete(Result.success(credentials.configure(args)))
            "credentials.list" -> complete(Result.success(credentials.list(args["url"])))
            "credentials.remove" -> complete(Result.success(credentials.remove(args)))
            "clone", "empty" -> enqueue(method, null, args, complete)
            "clone.pending" -> complete(Result.success(dao.history(null).asSequence()
                .filter { it.state == "COMPLETED" && File(staging, "${it.id}/ready").isFile && File(staging, "${it.id}/source").isDirectory }
                .map { row -> mapOf("inspectionId" to row.id, "reference" to JSONObject(row.record).optString("reference"),
                    "startedAt" to row.startedAt, "operation" to JSONObject(row.record).optString("operation")) }.toList()))
            "clone.inspect" -> {
                val stage = staged(args)
                async(complete) { stagedMetadata(stage, args["workingDirectory"]) }
            }
            "clone.commit" -> {
                val stage = staged(args)
                val settings = args["config"] as? Map<*, *> ?: gitError("GIT_ARGUMENT_INVALID", "Configure the imported project.")
                val id = projects.registerGit(File(stage, "source"), settings)
                ProjectPathResolver.deleteTree(stage)
                events.emit("git.repositoryChanged", id)
                complete(Result.success(id))
            }
            "clone.discard" -> {
                ProjectPathResolver.deleteTree(staged(args))
                complete(Result.success(null))
            }
            else -> if (method.startsWith("github.")) {
                if (apiRequests >= 3) gitError("GIT_OPERATION_BUSY", "Wait for the current GitHub request.")
                apiRequests++
                githubWorker.execute {
                    val result = runCatching { github.execute(method.removePrefix("github."), args) }
                    supervisor.execute { apiRequests--; complete(result) }
                }
            } else if (method in MUTATING) {
                enqueue(method, requireProject(project), args, complete)
            } else {
                val id = requireProject(project)
                if (uses(id) || reading.size + jobs.size >= 6)
                    gitError("GIT_OPERATION_BUSY", "Wait for current Source Control operations.")
                reading += id
                worker.execute {
                    val result = runCatching {
                        GitRepository(projects.source(id), executor, GitJobControl(), credential = credentials::header)
                            .execute(method, args)
                    }
                    supervisor.execute { reading -= id; complete(result) }
                }
            }
        }
    }

    private fun enqueue(method: String, project: String?, args: Map<*, *>, complete: (Result<Any?>) -> Unit) {
        if (jobs.size >= 3 || project != null && uses(project))
            gitError("GIT_OPERATION_BUSY", "Wait for the current project operation to finish.")
        val worktree = method in WORKTREE
        val reference = if (method == "clone") GitPolicy.url(args["url"]) else
            listOfNotNull((args["remote"] as? String)?.let(GitPolicy::remote),
                (args["branch"] as? String)?.takeIf(String::isNotEmpty)?.let(GitPolicy::ref)).joinToString("/").ifEmpty { null }
        if (method in CONFIRMED) args.confirm()
        if (method == "deploy.execute") {
            GitPolicy.revision(args["approvedTarget"])
            if (args["runBuildScript"] == true || args["pullStrategy"]?.let { it != "FAST_FORWARD_ONLY" } == true)
                gitError("GIT_OPERATION_UNSUPPORTED", "Guided deployment currently supports fast-forward updates and optional npm installation.")
            if (args["restoreTunnel"] == true && args["restartAfterSuccess"] != true)
                gitError("DEPLOYMENT_VALIDATION_FAILED", "Start the server before restoring its tunnel.")
        }
        val job = Job(UUID.randomUUID().toString(), method, project,
            project?.let { projects.config(it).optString("name") }, worktree, reference = reference)
        jobs[job.id] = job
        try {
            if (project != null) lifecycle.reserve(project, worktree, args["stopServer"] == true)
            publish(job, "git.operationStarted")
        } catch (failure: Exception) {
            jobs.remove(job.id)
            throw failure
        }
        complete(Result.success(job.wire()))
        val deadline = System.currentTimeMillis() + 135_000
        awaitStop(job, args, deadline)
    }

    private fun awaitStop(job: Job, args: Map<*, *>, deadline: Long) {
        val project = job.project
        if (job.control.cancelled) {
            finish(job, GitFailure("GIT_OPERATION_CANCELLED", "Git operation cancelled."))
        } else if (project == null || !job.worktree || lifecycle.stopped(project)) {
            job.state = "RUNNING"
            phase(job, if (job.method == "clone") "Cloning repository" else if (job.method == "empty") "Preparing project"
                else if (job.method == "deploy.execute") "Fast-forward update" else "Running Git")
            worker.execute { run(job, args) }
        } else if (System.currentTimeMillis() >= deadline) {
            finish(job, GitFailure("GIT_OPERATION_TIMEOUT", "The associated server or tunnel did not stop in time."))
        } else {
            if (job.state != "STOPPING_SERVER") {
                job.state = "STOPPING_SERVER"
                phase(job, "Stopping server and tunnel")
            }
            supervisor.schedule({ awaitStop(job, args, deadline) }, 200, TimeUnit.MILLISECONDS)
        }
    }

    private fun run(job: Job, args: Map<*, *>) {
        var before = emptyMap<String, String>()
        var old: String? = null
        var head: String? = null
        val outcome = runCatching {
            job.control.check()
            if (job.project == null) {
                val stage = File(staging, job.id)
                val source = File(stage, "source")
                check(stage.mkdir())
                try {
                    if (job.method == "clone") {
                        GitRepository(stage, executor, job.control, credential = credentials::header, progress = { progress(job, it) })
                            .clone(GitPolicy.url(args["url"]), source, args)
                    } else {
                        check(source.mkdir())
                        File(source, "package.json").writeText("""{"name":"nodehost-project","private":true,"scripts":{"start":"node server.js"}}""")
                        File(source, "server.js").writeText("""
                            const http = require('node:http');
                            http.createServer((request, response) => {
                              response.end('NodeHost project\n');
                            }).listen(Number(process.env.PORT || 3000), process.env.HOST || '127.0.0.1');
                        """.trimIndent() + "\n")
                    }
                    job.control.check()
                    val metadata = stagedMetadata(stage, args["workingDirectory"]) + ("origin" to job.reference)
                    job.control.check()
                    File(stage, "ready").writeText(metadata["workingDirectory"].toString())
                    metadata
                } catch (failure: Exception) {
                    ProjectPathResolver.deleteTree(stage)
                    throw failure
                }
            } else {
                val root = projects.source(job.project)
                val repo = GitRepository(root, executor, job.control, job.project, job.id, credentials::header) { progress(job, it) }
                if (job.method != "init") {
                    repo.config()
                    old = repo.head()
                }
                if (job.worktree) before = lifecycle.fingerprint(job.project)
                val result = repo.execute(if (job.method == "deploy.execute") "pull" else job.method, args)
                head = repo.head()
                result
            }
        }
        supervisor.execute {
            job.previous = old
            job.head = head
            val project = job.project
            val cancelledImport = project == null && job.control.cancelled && outcome.isSuccess
            if (cancelledImport) {
                worker.execute {
                    runCatching { ProjectPathResolver.deleteTree(File(staging, job.id)) }
                    supervisor.execute { finish(job, GitFailure("GIT_OPERATION_CANCELLED", "Git operation cancelled.")) }
                }
                return@execute
            }
            val failure = outcome.exceptionOrNull()
            if (project != null && job.worktree && before.isNotEmpty()) {
                runCatching { lifecycle.reconcile(project, before) }
                events.emit("file.modified", project, payload = mapOf("paths" to emptyList<String>(), "truncated" to true))
            }
            if (project != null) {
                events.emit("git.repositoryChanged", project)
                val conflicts = (outcome.getOrNull() as? Map<*, *>)?.get("conflicts") as? List<*>
                if (!conflicts.isNullOrEmpty()) events.emit("git.conflictDetected", project)
            }
            if (failure != null) finish(job, safeError(failure))
            else {
                job.result = outcome.getOrNull()
                job.exit = 0
                if (job.method == "deploy.execute") deploy(job, args) else finish(job)
            }
        }
    }

    private fun deploy(job: Job, args: Map<*, *>) {
        val project = requireNotNull(job.project)
        try {
            job.control.check()
            phase(job, "Validate launch configuration")
            lifecycle.validate(project)
            if (args["installDependencies"] == true) {
                phase(job, "Install dependencies")
                job.installJob = lifecycle.install(project)
                job.packageJob = job.installJob
            }
            continueDeployment(job, args, System.currentTimeMillis() + 900_000)
        } catch (failure: Exception) {
            finish(job, deploymentError(failure))
        }
    }

    private fun continueDeployment(job: Job, args: Map<*, *>, deadline: Long) {
        val project = requireNotNull(job.project)
        if (jobs[job.id] !== job) return
        try {
            val install = job.installJob
            if (install != null) {
                val state = lifecycle.installState(project, install)
                if (state in setOf("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")) {
                    job.control.check()
                    if (state != "COMPLETED") gitError("DEPLOYMENT_VALIDATION_FAILED", "Dependency installation did not complete. The server is stopped.")
                    job.installJob = null
                } else {
                    if (job.control.cancelled || System.currentTimeMillis() >= deadline) lifecycle.cancelInstall(project, install)
                    scheduleDeploy(job, args, deadline)
                    return
                }
            }
            job.control.check()
            if (args["restartAfterSuccess"] != true) {
                finish(job)
                return
            }
            phase(job, "Start server")
            lifecycle.launch(project)
            job.launched = true
            phase(job, "Verify server readiness")
            awaitReady(job, args, System.currentTimeMillis() + 135_000, false)
        } catch (failure: Exception) {
            if (job.launched) runCatching { lifecycle.stop(project) }
            finish(job, deploymentError(failure))
        }
    }

    private fun scheduleDeploy(job: Job, args: Map<*, *>, deadline: Long) {
        supervisor.schedule({ continueDeployment(job, args, deadline) }, 300, TimeUnit.MILLISECONDS)
    }

    private fun awaitReady(job: Job, args: Map<*, *>, deadline: Long, tunnelStarted: Boolean) {
        val project = requireNotNull(job.project)
        try {
            job.control.check()
            if (System.currentTimeMillis() >= deadline || lifecycle.serverState(project) in setOf("FAILED", "STOPPED", "UNHEALTHY"))
                gitError("DEPLOYMENT_VALIDATION_FAILED", "The updated server did not reach readiness.")
            if (lifecycle.serverState(project) == "RUNNING") {
                if (args["restoreTunnel"] != true) {
                    finish(job)
                    return
                }
                if (!tunnelStarted) {
                    phase(job, "Restore public tunnel")
                    lifecycle.restoreTunnel(project)
                    supervisor.schedule({ awaitReady(job, args, System.currentTimeMillis() + 90_000, true) }, 400, TimeUnit.MILLISECONDS)
                    return
                }
                val tunnel = lifecycle.tunnelState(project)
                if (tunnel["phase"] == "FAILED")
                    gitError("DEPLOYMENT_VALIDATION_FAILED", "The updated server’s public tunnel failed.")
                if (tunnel["publicVerified"] == true) {
                    finish(job)
                    return
                }
            }
            supervisor.schedule({ awaitReady(job, args, deadline, tunnelStarted) }, 400, TimeUnit.MILLISECONDS)
        } catch (failure: Exception) {
            runCatching { lifecycle.stop(project) }
            finish(job, deploymentError(failure))
        }
    }

    private fun requireProject(project: String?): String =
        (project ?: gitError("GIT_REPOSITORY_NOT_FOUND", "Select a NodeHost project.")).also { projects.config(it) }

    private fun staged(args: Map<*, *>): File {
        val id = args.string("inspectionId", 36)
        val valid = runCatching { UUID.fromString(id).toString() }.getOrNull() == id
        val path = File(staging, id)
        if (!valid || !File(path, "source").isDirectory || path.canonicalFile != path.absoluteFile ||
            !File(path, "ready").isFile || dao.job(id)?.state != "COMPLETED" || id in jobs)
            gitError("GIT_REPOSITORY_NOT_FOUND", "The staged import is unavailable.")
        return path
    }

    private fun stagedMetadata(stage: File, requested: Any?): Map<String, Any?> {
        val source = File(stage, "source")
        val setting = requested ?: File(stage, "ready").takeIf { it.isFile }?.readText()
        val working = if (setting == null || setting == "." || setting == "") "." else GitPolicy.path(setting)
        val directory = if (working == ".") source else Importer.entry(source, working)
        val manifest = File(directory, "package.json")
        val content = if (manifest.isFile) Importer.inspectSource(directory) else mapOf(
            "name" to "Git project", "entries" to emptyList<String>(), "scripts" to emptyMap<String, String>(), "hasDependencies" to false)
        return content + mapOf("inspectionId" to stage.name, "workingDirectory" to working, "packageFound" to manifest.isFile)
    }

    private fun async(complete: (Result<Any?>) -> Unit, block: () -> Any?) {
        if (apiRequests >= 3) gitError("GIT_OPERATION_BUSY", "Wait for the current Source Control request.")
        apiRequests++
        worker.execute {
            val result = runCatching(block)
            supervisor.execute { apiRequests--; complete(result) }
        }
    }

    private fun jobStatus(id: String): Map<String, Any?> = jobs[id]?.wire() ?: recent[id] ?:
        dao.job(id)?.let { JSONObject(it.record).toMap() }
        ?: gitError("GIT_OPERATION_NOT_FOUND", "This Git operation is unavailable.")

    private fun cancel(id: String): Any {
        val job = jobs[id] ?: return jobStatus(id)
        if (!job.control.cancelled) {
            job.control.cancel()
            job.state = "CANCELLING"
            publish(job, "git.operationProgress")
        }
        return job.wire()
    }

    private fun phase(job: Job, step: String) {
        job.step?.let { job.steps[it] = "COMPLETE" }
        job.step = step
        job.steps[step] = "RUNNING"
        publish(job, "git.operationProgress")
    }

    private fun progress(job: Job, message: String) {
        supervisor.execute {
            if (jobs[job.id] === job && job.state == "RUNNING")
                events.emit("git.operationProgress", job.project, payload = mapOf("jobId" to job.id, "progress" to message))
        }
    }

    private fun publish(job: Job, event: String) {
        val record = job.wire(false)
        dao.save(GitOperationRow(job.id, job.project, job.start, job.state, JSONObject(record).toString()))
        events.emit(event, job.project, payload = record)
    }

    private fun finish(job: Job, failure: GitFailure? = null) {
        job.failure = failure
        job.exit = failure?.exit ?: job.exit
        job.finished = System.currentTimeMillis()
        val conflicts = (job.result as? Map<*, *>)?.get("conflicts") as? List<*>
        val unresolved = !conflicts.isNullOrEmpty() || ((job.result as? Map<*, *>)?.get("changes") as? List<*>)
            ?.any { (it as? Map<*, *>)?.get("kind") == "conflict" } == true
        job.state = when {
            failure?.code == "GIT_OPERATION_CANCELLED" -> "CANCELLED"
            failure != null -> "FAILED"
            unresolved -> "CONFLICT"
            else -> "COMPLETED"
        }
        job.step?.let { job.steps[it] = if (failure == null) "COMPLETE" else job.state }
        jobs.remove(job.id)
        recent[job.id] = job.wire()
        while (recent.size > 24) recent.remove(recent.keys.first())
        publish(job, if (failure == null) "git.operationCompleted" else "git.operationFailed")
        dao.prune(job.project)
    }

    private fun recover() {
        if (recovered) return
        recovered = true
        val interrupted = dao.interrupted()
        for (row in interrupted) {
            val record = JSONObject(row.record).put("state", "INTERRUPTED").put("completedAt", System.currentTimeMillis())
                .put("message", "NodeHost stopped while this Git operation was active.")
            dao.save(row.copy(state = "INTERRUPTED", record = record.toString()))
        }
        worker.execute {
            for (row in interrupted.filter { it.projectId == null }) {
                runCatching { ProjectPathResolver.deleteTree(File(staging, row.id)) }
            }
            val cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(12)
            staging.listFiles().orEmpty().filter { it.lastModified() < cutoff }
                .forEach { runCatching { ProjectPathResolver.deleteTree(it) } }
        }
    }

    companion object {
        private val WORKTREE = setOf("branches.switch", "ignore.apply", "pull", "merge", "mergeAbort",
            "conflict.resolve", "stash.create", "stash.apply", "stash.pop", "deploy.execute")
        private val CONFIRMED = WORKTREE + setOf("commit", "mergeContinue", "push", "stash.delete",
            "branches.delete", "remotes.remove")
        private val MUTATING = WORKTREE + setOf("init", "identity.set", "stage", "unstage", "commit", "branches.create",
            "branches.rename", "branches.delete", "branches.upstream", "remotes.add", "remotes.update", "remotes.rename",
            "remotes.remove", "fetch", "push", "mergeContinue", "stash.delete")

        private fun operation(method: String) = when (method) {
            "deploy.execute" -> "DEPLOY"
            else -> method.replace('.', '_').uppercase()
        }

        fun safeError(failure: Throwable): GitFailure = when (failure) {
            is GitFailure -> failure
            else -> {
                val code = failure.message.orEmpty().substringBefore(':')
                if (code in setOf("PROJECT_NOT_FOUND", "GIT_OPERATION_BUSY", "GIT_SERVER_RUNNING", "PACKAGE_NOT_FOUND",
                    "INVALID_CONFIG", "TRUST_REQUIRED", "UNSUPPORTED_SCRIPT", "DEPLOYMENT_VALIDATION_FAILED"))
                    GitFailure(code, failure.message.orEmpty().substringAfter(": ", "Review project configuration."))
                else GitFailure("GIT_OPERATION_FAILED", "The Git operation could not be completed. Review repository state.")
            }
        }

        private fun deploymentError(failure: Throwable) = (failure as? GitFailure)
            ?: GitFailure("DEPLOYMENT_VALIDATION_FAILED", "Review launch configuration and dependency status. The server is stopped.")
    }
}
