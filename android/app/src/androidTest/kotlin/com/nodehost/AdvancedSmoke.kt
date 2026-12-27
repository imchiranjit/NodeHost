package com.nodehost

import android.app.Instrumentation
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.room.Room
import io.flutter.plugin.common.EventChannel
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AdvancedSmoke(private val instrument: Instrumentation, private val manager: Manager) {
    private val context: Context get() = instrument.targetContext
    private val created = mutableListOf<String>()

    fun run() {
        try {
            transitionsAndBudget()
            migration()
            runtimeVerification()
            launchAndEnvironment()
            recovery()
            healthAndBulk()
            bootSelection()
            dependencyChanges()
            rotation()
            eventDelivery()
        } finally {
            for (id in created) task { manager.stop(id) }
            for (id in created) {
                await("fixture shutdown $id") { state(id) == "STOPPED" }
                task { manager.remove(id) }
            }
        }
    }

    private fun transitionsAndBudget() {
        check(ServerState.STOPPED.canTransitionTo(ServerState.STARTING))
        check(!ServerState.STOPPED.canTransitionTo(ServerState.RUNNING))
        check(ServerState.RUNNING.canTransitionTo(ServerState.UNHEALTHY))
        val policy = RestartPolicy(RestartMode.ON_FAILURE, maxRetries = 2, failureWindowMs = 5000, maximumDelayMs = 2000)
        val budget = RestartBudget()
        check(policy.permits(true) && !policy.permits(false))
        check(budget.next(1000, policy)?.number == 1 && policy.delay(1) == 1000L)
        check(budget.next(2000, policy)?.number == 2 && policy.delay(3) == 2000L)
        check(budget.next(2100, policy) == null)
        check(budget.next(6000, policy) == null)
        budget.reset()
        check(budget.next(6001, policy)?.number == 1)
        val source = File(context.cacheDir, "path-test-${UUID.randomUUID()}").apply { mkdir() }
        try {
            check(runCatching { Importer.entry(source, "../outside.js") }.isFailure)
            check(runCatching { LaunchConfig(source, JSONObject().put("workingDirectory", "..")) }.isFailure)
            check(EnvironmentManager.parseDotEnv("export A='literal \$x'\nB=two # comment") == mapOf("A" to "literal \$x", "B" to "two"))
        } finally { source.delete() }
        signal("states_restart_budget_containment_and_dotenv")
    }

    private fun migration() {
        val name = "advanced-migration-${UUID.randomUUID()}.db"
        val path = context.getDatabasePath(name)
        val project = UUID.randomUUID().toString()
        val secret = "synthetic-legacy-secret-${UUID.randomUUID()}"
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE projects (id TEXT NOT NULL PRIMARY KEY, configuration TEXT NOT NULL)")
            db.execSQL("""
                CREATE TABLE tunnels (projectId TEXT NOT NULL PRIMARY KEY, enabled INTEGER NOT NULL,
                  mode TEXT NOT NULL, hostname TEXT, accessProtected INTEGER NOT NULL, tokenCiphertext BLOB, tokenIv BLOB,
                  FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE)
            """.trimIndent())
            db.execSQL("INSERT INTO projects VALUES (?, ?)", arrayOf(project,
                JSONObject().put("name", "Legacy project").put("port", 19350).put("environment", JSONObject().put("DEMO", secret)).toString()))
            db.execSQL("INSERT INTO tunnels VALUES (?, 1, 'named', 'fixture.example.net', 1, ?, ?)",
                arrayOf(project, byteArrayOf(1, 2, 3), byteArrayOf(4, 5)))
            db.version = 2
        }
        try {
            val store = Room.databaseBuilder(context, Store::class.java, name)
                .addMigrations(Store.advancedManagement, Store.encryptedEnvironments, Store.dependencyStates, Store.diagnosticPid, Store.packageManagement, Store.resourceMonitoring, Store.sourceControl, Store.nativeMedia)
                .build()
            try {
                    val restored = requireNotNull(store.projects().get(project))
                    check(JSONObject(restored.configuration).getInt("port") == 19350 && secret !in restored.configuration)
                    val tunnel = requireNotNull(store.tunnels().get(project))
                    check(tunnel.hostname == "fixture.example.net" && tunnel.accessProtected && tunnel.enabled)
                    check(tunnel.tokenCiphertext!!.contentEquals(byteArrayOf(1, 2, 3)))
                    val profile = store.environment().profiles(project).single()
                    val variable = store.environment().variables(profile.id).single()
                    check(variable.iv?.size == 12 && !variable.value.contentEquals(secret.toByteArray()))
                    check(EnvironmentManager(store).load(project)["DEMO"] == secret)
                    val operation = UUID.randomUUID().toString()
                    store.git().save(com.nodehost.git.GitOperationRow(operation, project, 1L, "COMPLETED", "{}"))
                    check(store.git().job(operation)?.projectId == project)
                    store.projects().remove(project)
                    check(store.git().job(operation) == null)
                    check(store.tunnels().get(project) == null && store.environment().profiles(project).isEmpty() &&
                        store.environment().variables(profile.id).isEmpty())
            } finally { store.close() }
        } finally { context.deleteDatabase(name) }
        signal("room_v2_to_v9_configuration_tunnel_ciphertext_and_cascades")
    }

    private fun runtimeVerification() {
        val location = File(context.cacheDir, "runtime-test-${UUID.randomUUID()}").apply { mkdir() }
        try {
            val runtime = RuntimeManager(context, location)
            check(runtime.verify()["ok"] == true)
            val cli = runtime.npm()
            check(cli.isFile && runtime.verify()["ok"] == true)
            cli.appendText("\n// fixture corruption")
            check(runtime.verify()["ok"] == false)
            check(cli.delete())
            check(runtime.verify()["ok"] == false)
            runtime.npm(repair = true)
            check(runtime.verify()["ok"] == true)
        } finally { location.deleteRecursively() }
        signal("runtime_module_smoke_corruption_missing_file_and_repair")
    }

    private fun launchAndEnvironment() {
        val id = fixture(19330)
        task {
            manager.update(id, mapOf("nodeArguments" to listOf("--max-old-space-size=256"),
                "scriptArguments" to listOf("server", "literal string", "a; b")))
            val env = manager.environment
            val p = env.command("createProfile", id, mapOf("name" to "Production")) as String
            env.command("setVariable", id, mapOf("profileId" to p, "name" to "FIXTURE_SECRET", "secret" to true,
                "value" to "nodehost-instrumentation-secret"))
            env.command("setActiveProfile", id, mapOf("profileId" to p))
            check("nodehost-instrumentation-secret" !in env.command("listProfiles", id, emptyMap<String, String>()).toString())
            check("FIXTURE_SECRET" !in (env.command("export", id, emptyMap<String, String>()) as Map<*, *>))
            manager.start(id)
            manager.start(id)
        }
        await("direct server ready") { state(id) == "RUNNING" }
        val body = JSONObject(request(19330).second)
        check(body.getBoolean("hasFixtureSecret") && body.getJSONArray("args").getString(1) == "literal string")
        check(body.getJSONArray("args").getString(2) == "a; b")
        check(body.getJSONArray("flags").getString(0) == "--max-old-space-size=256")
        await("redacted output") { "[REDACTED]" in task { manager.readLogs(id) } }
        check("nodehost-instrumentation-secret" !in task { manager.readLogs(id) })
        check(task { manager.getHistory(id, 10).single()["launcherPid"] } is Int)
        task { manager.stop(id); manager.stop(id) }
        await("graceful stop") { state(id) == "STOPPED" }
        check(task { manager.getHistory(id, 10).single()["exitCode"] } == 0)
        await("drained shutdown output") { "Graceful SIGTERM" in task { manager.readLogs(id) } }

        for (script in listOf("start", "custom")) {
            task {
                manager.update(id, mapOf("launchMode" to "NPM_SCRIPT", "trustedNpmScripts" to true,
                    "scriptName" to script, "nodeArguments" to emptyList<String>(),
                    "scriptArguments" to listOf("check-spawn", "literal argument", "literal; shell", "\$(echo injected)")))
                manager.start(id)
            }
            await("npm $script ready") {
                val phase = state(id)
                check(phase != "FAILED") { task { manager.readLogs(id) } }
                phase == "RUNNING"
            }
            val data = JSONObject(request(19330).second)
            check(data.getString("npmEvent") == script && data.getString("spawnNode") == "42")
            check(data.getJSONArray("args").getString(1) == "literal argument")
            check(data.getJSONArray("args").getString(2) == "literal; shell")
            check(data.getJSONArray("args").getString(3) == "\$(echo injected)")
            task { manager.stop(id) }
            await("npm stopped") { state(id) == "STOPPED" }
        }
        task {
            check(runCatching { manager.update(id, mapOf("scriptName" to "desktop")) }.exceptionOrNull()
                ?.message?.startsWith("UNSUPPORTED_SCRIPT") == true)
        }
        signal("node_arguments_profiles_redaction_idempotence_graceful_npm_lifecycle_spawn_and_history")
    }

    private fun recovery() {
        val recover = fixture(19339)
        task {
            manager.update(recover, mapOf("scriptArguments" to listOf("crash-once"), "restartPolicy" to mapOf(
                "mode" to "ON_FAILURE", "initialDelayMs" to 600)))
            manager.start(recover)
        }
        await("server recovers and serves") { state(recover) == "RUNNING" }
        check(JSONObject(request(19339).second).getInt("port") == 19339)
        check(task { manager.getHistory(recover, 5).map { it["status"] } } == listOf("ACTIVE", "FAILED"))
        task { manager.stop(recover) }
        await("recovered fixture stopped") { state(recover) == "STOPPED" }

        val id = fixture(19331)
        task {
            manager.update(id, mapOf("scriptArguments" to listOf("crash"), "restartPolicy" to mapOf(
                "mode" to "ON_FAILURE", "maxRetries" to 2, "initialDelayMs" to 600, "maximumDelayMs" to 1000)))
            manager.start(id)
        }
        await("crash loop exhausted", 16000) {
            state(id) == "FAILED" && (snapshot(id)["error"] as? String)?.startsWith("RESTART_LIMIT") == true
        }
        val history = task { manager.getHistory(id, 10) }
        check(history.size == 3 && history.map { it["generation"] }.toSet().size == 3)
        check(history.all { it["exitCode"] == 17 })
        task {
            manager.update(id, mapOf("restartPolicy" to mapOf("mode" to "ON_FAILURE", "initialDelayMs" to 3500)))
            manager.start(id)
        }
        await("pending retry") { state(id) == "RESTARTING" }
        task { manager.stop(id) }
        Thread.sleep(4000)
        check(state(id) == "STOPPED" && task { manager.getHistory(id, 10).size } == 4)
        signal("restart_backoff_crash_loop_and_manual_stop")
    }

    private fun healthAndBulk() {
        val a = fixture(19332)
        val b = fixture(19333)
        val collision = fixture(19333)
        task {
            manager.update(a, mapOf("scriptArguments" to listOf("delayed"), "healthCheck" to mapOf(
                "enabled" to true, "type" to "HTTP", "path" to "/health", "intervalSeconds" to 1,
                "timeoutSeconds" to 1, "startupGraceSeconds" to 0, "failureThreshold" to 1)))
            manager.update(b, mapOf("scriptArguments" to listOf("ignore-term"), "shutdownTimeoutMs" to 400))
        }
        val start = task { manager.startBulk(BulkOperations.Action.START, listOf(a, b, collision)) }
        val startId = start["jobId"] as String
        await("bulk start") { task { manager.bulkStatus(startId)["finished"] } == true }
        val summary = task { manager.bulkStatus(startId) }
        check((summary["successful"] as List<*>).size == 2 && (summary["failed"] as Map<*, *>).size == 1) { summary }
        check(task { manager.getHealth(a)["status"] } == "HEALTHY")
        check(request(19332, "/fail-health").first == 200)
        await("unhealthy") { state(a) == "UNHEALTHY" }
        check(request(19332, "/restore-health").first == 200)
        await("healthy again") { state(a) == "RUNNING" }

        ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", 19334))
            val external = fixture(19334)
            check(task { runCatching { manager.start(external) }.exceptionOrNull()?.message?.startsWith("PORT_IN_USE") } == true)
            check(!it.isClosed)
        }
        val stop = task { manager.startBulk(BulkOperations.Action.STOP, listOf(a, b)) }
        await("bulk stop and forced shutdown") { task { manager.bulkStatus(stop["jobId"] as String)["finished"] } == true }
        check(state(a) == "STOPPED" && state(b) == "STOPPED")
        check(runCatching { request(19332) }.isFailure && runCatching { request(19333) }.isFailure)
        check(task { manager.getHistory(b, 1).single()["exitCode"] } == 137)
        signal("http_health_recovery_bulk_partial_failure_port_reservation_and_forced_shutdown")
    }

    private fun bootSelection() {
        val id = fixture(19336)
        val ignored = fixture(19337)
        val job = task {
            manager.update(id, mapOf("autoStartOnBoot" to true, "startupDelaySeconds" to 1))
            // Test the selection logic without rebooting or starting any pre-existing projects.
            check(manager.bootProjects().map { it.id } == listOf(id))
            manager.startBulk(BulkOperations.Action.RESTORE)
        }
        check(state(id) == "STOPPED")
        await("explicit boot project restoration") { task { manager.bulkStatus(job["jobId"] as String)["finished"] } == true }
        check(state(id) == "RUNNING" && state(ignored) == "STOPPED")
        check(task { manager.tunnels.snapshot(id)["phase"] } == "STOPPED")
        task { manager.stop(id) }
        await("boot fixture stopped") { state(id) == "STOPPED" }
        signal("user_initiated_boot_selection_delay_and_tunnel_opt_in")
    }

    private fun dependencyChanges() {
        val id = fixture(19338)
        val source = File(context.filesDir, "nodehost/projects/$id/source")
        val pkg = File(source, "package.json")
        val lock = File(source, "package-lock.json")
        val runtime = task { manager.runtimeManager }
        val store = Store.open(context)
        val dependencies = DependencyManager(store.dependencies(), runtime)
        try {
            check(dependencies.current(id, source, "").status == "NOT_REQUIRED")
            pkg.writeText(JSONObject(pkg.readText()).put("dependencies", JSONObject().put("fixture", "1.0.0")).toString())
            check(dependencies.current(id, source, "").status == "NEEDS_INSTALL")
            check(File(source, "node_modules").mkdir())
            lock.writeText("{}")
            dependencies.begin(id, "fixture-install")
            check(dependencies.current(id, source, "").status == "INSTALLING")
            dependencies.finish(id, "fixture-install", source, 0, false)
            val ready = dependencies.current(id, source, "")
            check(ready.status == "READY" && ready.fingerprint != null)
            lock.writeText(JSONObject().put("lockfileVersion", 3).toString())
            check(dependencies.current(id, source, "").status == "STALE")
            dependencies.finish(id, "fixture-cancel", source, 143, true)
            check(dependencies.current(id, source, "").status == "CANCELLED")
            dependencies.finish(id, "fixture-retry", source, 0, false)
            check(File(source, "node_modules").delete())
            check(dependencies.current(id, source, "").status == "STALE")
        } finally { store.close() }
        val cancel = fixture(19340)
        val jobId = task {
            manager.install(cancel).also { manager.cancelInstall(cancel, it) }
        }
        await("real npm cancellation") {
            val info = task { manager.dependencyStatus(cancel) }
            info["jobId"] == jobId && info["status"] == "CANCELLED"
        }
        check(state(cancel) == "STOPPED")
        signal("dependency_fingerprint_lockfile_missing_modules_and_cancelled_state")
    }

    private fun rotation() {
        val id = fixture(19335)
        val settings = task { manager.settings.read() }
        try {
            task {
                manager.settings.update(mapOf("logFiles" to 2, "logBytes" to 65536))
                manager.update(id, mapOf("scriptArguments" to listOf("logs")))
                manager.start(id)
            }
            val dir = File(context.filesDir, "nodehost/projects/$id/logs")
            await("log rotation") { File(dir, "entries.1.jsonl").isFile }
            await("logging fixture ready") { state(id) == "RUNNING" }
            await("stdout and stderr markers retained after the burst") {
                check(request(19335, "/log-marker").first == 200)
                task {
                    "stdout marker after burst" in manager.readLogs(id, stream = "stdout") &&
                        "stderr marker after burst" in manager.readLogs(id, stream = "stderr")
                }
            }
            check(dir.listFiles().orEmpty().all { it.length() <= 65536 })
            task { manager.stop(id) }
            await("logging fixture stopped") { state(id) == "STOPPED" }
        } finally {
            task { manager.settings.update(mapOf("logFiles" to settings.logFiles, "logBytes" to settings.logBytes)) }
        }
        signal("structured_stdout_stderr_and_bounded_rotation")
    }

    private fun eventDelivery() {
        val queue = LinkedBlockingQueue<Map<*, *>>()
        val handler = manager.events.handler()
        val sink = object : EventChannel.EventSink {
            override fun success(event: Any?) {
                check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                queue.offer(event as Map<*, *>)
            }
            override fun error(code: String, message: String?, details: Any?) = error(code)
            override fun endOfStream() = Unit
        }
        instrument.runOnMainSync { handler.onListen(null, sink) }
        val first = requireNotNull(queue.poll(5, TimeUnit.SECONDS))
        check(first["type"] == "snapshot.required")
        task { manager.events.emit("test.fixture", payload = mapOf("safe" to true)) }
        var last = (first["sequence"] as Number).toLong()
        do {
            val next = requireNotNull(queue.poll(5, TimeUnit.SECONDS))
            val sequence = (next["sequence"] as Number).toLong()
            check(sequence > last && next["version"] == 1)
            last = sequence
            if (next["type"] == "test.fixture") break
        } while (true)
        instrument.runOnMainSync { handler.onCancel(null); handler.onListen(null, sink) }
        await("event resubscription") {
            queue.poll()?.let { it["type"] == "snapshot.required" && (it["sequence"] as Number).toLong() > last } == true
        }
        instrument.runOnMainSync { handler.onCancel(null) }
        signal("event_sequence_main_looper_and_resubscription")
    }

    private fun fixture(port: Int): String {
        val zip = File.createTempFile("advanced-fixture", ".zip", context.cacheDir)
        try {
            ZipOutputStream(zip.outputStream()).use { out ->
                for (name in listOf("package.json", "server.js")) {
                    out.putNextEntry(ZipEntry(name))
                    instrument.context.assets.open("advanced/$name").use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            return task {
                val metadata = manager.inspect(Uri.fromFile(zip).toString())
                manager.commit(metadata["inspectionId"] as String, mapOf(
                    "name" to "Advanced smoke $port", "port" to port, "entryPath" to "server.js", "host" to "127.0.0.1",
                ))
            }.also(created::add)
        } finally { zip.delete() }
    }

    private fun request(port: Int, path: String = "/"): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:$port$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            return conn.responseCode to (conn.inputStream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally { conn.disconnect() }
    }

    private fun snapshot(id: String) = task { manager.list().single { it["id"] == id } }
    private fun state(id: String) = snapshot(id)["state"]
    private fun <T> task(block: () -> T): T = manager.work.submit(Callable(block)).get(30, TimeUnit.SECONDS)

    private fun await(label: String, timeout: Long = 12000, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready()) return
            Thread.sleep(100)
        }
        error("Timed out waiting for $label")
    }

    private fun signal(phase: String) = instrument.sendStatus(0, Bundle().apply { putString("phase", phase) })
}
