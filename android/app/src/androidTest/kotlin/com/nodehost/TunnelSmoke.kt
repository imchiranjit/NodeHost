package com.nodehost

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

/** Run manually on a physical device. Only the checked-in fixture ZIPs may be exposed. */
class TunnelSmoke : Instrumentation() {
    private lateinit var args: Bundle
    private lateinit var manager: Manager
    private val created = mutableListOf<String>()

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    override fun onStart() {
        val report = Bundle()
        var failure: Throwable? = null
        try {
            manager = Manager.get(targetContext)
            when (args.getString("suite")) {
                "media" -> {
                    val id = fixture("basic", "server.js", 19512)
                    val results = MediaSmoke(this, manager, id, 19512).run(args.getString("keepOutputs") == "true")
                    report.putString("media", JSONObject(results).toString())
                }
                "git" -> {
                    val id = fixture("basic", "server.js", 19501)
                    report.putString("git", GitSmoke(targetContext, manager, id).run(args.getString("network") == "public", args.getString("cancelUrl")))
                }
                "git-cancel-clone" -> {
                    val id = fixture("basic", "server.js", 19504)
                    report.putString("git", GitSmoke(targetContext, manager, id)
                        .cancelClone(requireNotNull(args.getString("cancelUrl"))))
                }
                "git-ui-create" -> {
                    val id = fixture("basic", "server.js", 19502)
                    val smoke = GitSmoke(targetContext, manager, id)
                    smoke.prepareUi()
                    task { manager.update(id, mapOf("name" to "NodeHost disposable Git UI fixture")) }
                    report.putString("fixtureProjectId", id)
                    created.remove(id)
                }
                "git-ui-remove" -> {
                    val id = requireNotNull(args.getString("fixtureId"))
                    task {
                        check(manager.list().single { it["id"] == id }["name"] == "NodeHost disposable Git UI fixture")
                    }
                    created.add(id)
                }
                "terminal" -> {
                    val id = fixture("basic", "server.js", 19390)
                    report.putString("terminal", TerminalSmoke(targetContext, context, manager, id).run())
                }
                "monitoring" -> {
                    val id = fixture("monitoring", "server.js", 19370)
                    val peer = fixture("esm", "index.mjs", 19371)
                    report.putString("monitoring", MonitoringSmoke(this, manager, id, peer).run())
                }
                "monitoring-history" -> MonitoringSmoke.historyRetention(targetContext)
                "monitoring-tunnel" -> {
                    check(args.getString("public") == "authorized-fixtures")
                    val id = fixture("basic", "server.js", 19372)
                    task { manager.start(id) }
                    await("monitoring fixture origin", 20_000) { state(id) == "RUNNING" }
                    task {
                        manager.tunnels.configure(id, mapOf("enabled" to true, "mode" to "quick"))
                        manager.tunnels.start(id, true)
                    }
                    await("monitoring connector readiness", 55_000) { tunnel(id)["connectorConnected"] == true }
                    val connector = connectorMetrics(setOf(id)).single()
                    val snapshot = tunnel(id)
                    val publicUrl = snapshot["publicUrl"] as? String
                    val origin = local(19372).getInt("pid")
                    val verified = if (publicUrl == null) false else runCatching {
                        val conn = URL("$publicUrl/metrics").openConnection(Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            conn.connectTimeout = 4500
                            conn.readTimeout = 4500
                            check(conn.responseCode == 200)
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            JSONObject(body).getInt("pid") == origin
                        } finally { conn.disconnect() }
                    }.getOrDefault(false)
                    report.putString("connectorMetrics", JSONObject(connector + ("publicRouteVerified" to verified)).toString())
                    task { manager.tunnels.stop(id) }
                    await("monitoring connector exit", 15_000) { tunnel(id)["phase"] == "STOPPED" }
                }
                "monitoring-ui-create" -> {
                    val id = fixture("monitoring", "server.js", 19370)
                    task { manager.update(id, mapOf("name" to "NodeHost disposable monitoring UI fixture")) }
                    report.putString("fixtureProjectId", id)
                    created.remove(id)
                }
                "monitoring-ui-remove" -> {
                    val id = requireNotNull(args.getString("fixtureId"))
                    task {
                        check(manager.list().single { it["id"] == id }["name"] == "NodeHost disposable monitoring UI fixture")
                        manager.stop(id)
                    }
                    created.add(id)
                }
                "packages" -> PackageSmoke(this, manager, fixture("basic", "server.js", 19350)).run()
                "packages-ui-create" -> {
                    val id = fixture("basic", "server.js", 19351)
                    task { manager.update(id, mapOf("name" to "NodeHost disposable package UI fixture")) }
                    report.putString("fixtureProjectId", id)
                    created.remove(id)
                }
                "packages-ui-remove" -> {
                    val id = requireNotNull(args.getString("fixtureId"))
                    task {
                        check(manager.list().single { it["id"] == id }["name"] == "NodeHost disposable package UI fixture")
                        manager.remove(id)
                    }
                }
                "advanced" -> AdvancedSmoke(this, manager).run()
                "local-hosting" -> runSmoke(public = false)
                "files" -> FileSmoke(this, manager, fixture("basic", "server.js", 19310)).run()
                "files-ui-create" -> {
                    val id = fixture("basic", "server.js", 19311)
                    task { manager.update(id, mapOf("name" to "NodeHost disposable file UI fixture")) }
                    report.putString("fixtureProjectId", id)
                    created.remove(id)
                }
                "files-ui-remove" -> {
                    val id = requireNotNull(args.getString("fixtureId"))
                    task {
                        check(manager.list().single { it["id"] == id }["name"] == "NodeHost disposable file UI fixture")
                        manager.remove(id)
                    }
                }
                else -> runSmoke()
            }
        } catch (error: Throwable) {
            failure = error
            report.putString("failure", android.util.Log.getStackTraceString(error))
            if (::manager.isInitialized) {
                for (id in created) runCatching {
                    val snapshot = tunnel(id).filterKeys { it != "publicUrl" }
                    val recentLogs = task { manager.tunnels.readLogs(id) }.takeLast(1800)
                    report.putString("fixture-$id", "$snapshot\n$recentLogs")
                }
            }
        } finally {
            if (::manager.isInitialized) {
                runCatching {
                    for (id in created) task { manager.stop(id) }
                    for (id in created) {
                        await("cleanup $id", 15_000) { state(id) in listOf("STOPPED", "FAILED") }
                        task { manager.remove(id) }
                    }
                }.onFailure {
                    if (failure == null) failure = it
                    report.putString("cleanup", android.util.Log.getStackTraceString(it))
                }
            }
        }
        report.putString("result", if (failure == null) "PASS" else "FAIL")
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private fun runSmoke(public: Boolean = true) {
        if (public) check(args.getString("public") == "authorized-fixtures") { "Explicit fixture exposure authorization is required." }
        check(task { manager.tunnels.runtimeInfo().getValue("available") } == true)
        val basic = fixture("basic", "server.js", 19300)
        val esm = fixture("esm", "index.mjs", 19301)
        val express = fixture("express", "server.js", 19302)
        task { manager.install(express) }
        await("npm install", 75_000) { task { manager.dependency(express).status } != "INSTALLING" }
        check(task { manager.dependency(express).status } == "READY") { task { manager.readLogs(express) } }
        task { manager.install(express) }
        await("npm ci", 75_000) { task { manager.dependency(express).status } != "INSTALLING" }
        check(task { manager.dependency(express).status } == "READY") { task { manager.readLogs(express) } }
        signal("npm_install_and_ci")

        for (id in created) task { manager.start(id) }
        for (id in created) await("local server", 23_000) { state(id) == "RUNNING" }
        val basicBody = local(19300)
        val expressBody = local(19302)
        check(local(19301).getInt("port") == 19301)
        signal("local_commonjs_esm_express")
        if (!public) return

        val refused = task { runCatching { manager.tunnels.start(basic, false) }.isFailure }
        check(refused && tunnel(basic)["publicUrl"] == null)
        check((tunnel(basic)["config"] as Map<*, *>)["enabled"] == false)
        val fake = "A".repeat(68)
        task {
            manager.tunnels.configure(basic, mapOf(
                "enabled" to true, "mode" to "named", "hostname" to "fixture.example.net", "token" to fake,
            ))
            manager.tunnels.configure(basic, mapOf("mode" to "named", "token" to "B".repeat(68)))
            manager.tunnels.start(basic, true)
        }
        await("invalid named token rejected by connector", 15_000) { tunnel(basic)["phase"] == "FAILED" }
        check(tunnel(basic)["publicUrl"] == null)
        check(local(19300).getInt("pid") == basicBody.getInt("pid"))
        val namedLogs = task { manager.tunnels.readLogs(basic) }
        check("Provided Tunnel token is not valid." in namedLogs && fake !in namedLogs && "B".repeat(68) !in namedLogs) { namedLogs }
        task { manager.tunnels.remove(basic) }
        signal("invalid_named_token_preserved_local_server")

        for (id in listOf(basic, express)) task {
            manager.tunnels.configure(id, mapOf("enabled" to true, "mode" to "quick"))
            manager.tunnels.start(id, true)
        }
        for (id in listOf(basic, express)) {
            await("public verification", 75_000) { tunnel(id)["publicVerified"] == true }
            check(tunnel(id)["connectorConnected"] == true)
        }
        if (args.getString("monitoring") == "verified") {
            val metrics = connectorMetrics(setOf(basic, express))
            signal("connector_metrics_measured", JSONObject(metrics.mapIndexed { index, row ->
                "connector${index + 1}" to row["connections"]
            }.toMap()))
        }
        val basicStart = tunnel(basic)
        val expressStart = tunnel(express)
        hostBarrier("public", JSONObject().put("basicUrl", basicStart["publicUrl"])
            .put("basicPid", basicBody.getInt("pid")).put("expressUrl", expressStart["publicUrl"])
            .put("expressPid", expressBody.getInt("pid")))

        if (args.getString("network") == "authorized") {
            signal("ready_for_network_loss")
            await("network loss", 60_000) {
                val a = tunnel(basic)
                val b = tunnel(express)
                a["phase"] == "RECONNECTING" && b["phase"] == "RECONNECTING" &&
                    a["publicVerified"] == false && b["publicVerified"] == false
            }
            check(local(19300).getInt("pid") == basicBody.getInt("pid"))
            check(local(19302).getInt("pid") == expressBody.getInt("pid"))
            signal("network_loss_observed")
            await("network recovery", 75_000) {
                tunnel(basic)["publicVerified"] == true && tunnel(express)["publicVerified"] == true
            }
            check(tunnel(basic)["publicUrl"] == basicStart["publicUrl"])
            check(tunnel(express)["publicUrl"] == expressStart["publicUrl"])
            signal("network_recovery_observed")
        }

        task { manager.tunnels.restart(basic, true) }
        check(tunnel(basic)["publicUrl"] == null)
        await("connector restarted", 75_000) {
            val state = tunnel(basic)
            state["generation"] != basicStart["generation"] && state["connectorConnected"] == true &&
                state["publicUrl"] != null
        }
        check(tunnel(basic)["publicUrl"] != basicStart["publicUrl"])
        check(local(19300).getInt("pid") == basicBody.getInt("pid"))
        check(tunnel(express)["publicUrl"] == expressStart["publicUrl"])
        val basicRestart = tunnel(basic)
        hostBarrier("restarted", JSONObject().put("basicUrl", basicRestart["publicUrl"])
            .put("basicPid", basicBody.getInt("pid")).put("expressUrl", expressStart["publicUrl"])
            .put("expressPid", expressBody.getInt("pid")))

        task { manager.tunnels.stop(basic) }
        check(tunnel(basic)["publicUrl"] == null)
        await("connector stopped", 15_000) { tunnel(basic)["phase"] == "STOPPED" }
        check(local(19300).getInt("pid") == basicBody.getInt("pid"))
        check(tunnel(express)["connectorConnected"] == true)

        // Signal only the fixture we just identified by its live origin response.
        check(local(19302).getInt("pid") == expressBody.getInt("pid"))
        android.os.Process.sendSignal(expressBody.getInt("pid"), 9)
        await("crashed origin and connector stopped", 15_000) {
            val nodeState = state(express)
            val connector = tunnel(express)
            check(nodeState != "FAILED" || connector["phase"] == "STOPPED" && connector["publicUrl"] == null)
            nodeState == "FAILED"
        }
        signal("crash_closed_connector_before_terminal_origin_state")
        check(runCatching { local(19302) }.isFailure)
        check(local(19301).getInt("port") == 19301)
        hostBarrier("closed", JSONObject().put("basicUrl", basicRestart["publicUrl"])
            .put("expressUrl", expressStart["publicUrl"]))
        signal("lifecycle_passed")
    }

    private fun fixture(name: String, entry: String, port: Int): String {
        val zip = File.createTempFile(name, ".zip", targetContext.cacheDir)
        return try {
            if (name == "monitoring") {
                java.util.zip.ZipOutputStream(zip.outputStream()).use { out ->
                    for (file in listOf("package.json", "server.js", "install.cjs")) {
                        out.putNextEntry(java.util.zip.ZipEntry(file))
                        context.assets.open("monitoring/$file").use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
            } else context.assets.open("$name.zip").use { data -> zip.outputStream().use { data.copyTo(it) } }
            task {
                val metadata = manager.inspect(Uri.fromFile(zip).toString())
                manager.commit(metadata.getValue("inspectionId") as String, mapOf(
                    "name" to "Tunnel smoke $name", "entryPath" to entry, "port" to port, "host" to "127.0.0.1",
                ))
            }.also(created::add)
        } finally {
            zip.delete()
        }
    }

    private fun local(port: Int): JSONObject {
        val conn = URL("http://127.0.0.1:$port/").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    private fun connectorMetrics(projects: Set<String>): List<Map<String, Any?>> {
        val settings = monitor("status") as Map<*, *>
        try {
            monitor("configure", mapOf("mode" to "HIGH_REFRESH"))
            var observed = emptyList<Map<String, Any?>>()
            await("real connector metrics", 28_000) {
                monitor("visible")
                val snapshot = monitor("tunnel.snapshot") as Map<*, *>
                val connectors = (snapshot["processes"] as? List<*>).orEmpty()
                    .filterIsInstance<Map<*, *>>().filter { it["projectId"] in projects }
                observed = connectors.mapNotNull { row ->
                    val metrics = row["metrics"] as? Map<*, *> ?: return@mapNotNull null
                    fun value(key: String) = (metrics[key] as? Map<*, *>)?.get("value")
                    val count = value("tunnelConnections") as? Number
                    val pid = row["pid"] as? Int
                    if (pid == null || count == null || count.toInt() <= 0) null
                    else mapOf("connections" to count, "pid" to pid, "requests" to value("tunnelRequests"),
                        "requestErrors" to value("tunnelRequestErrors"), "inFlight" to value("tunnelInFlight"),
                        "bandwidth" to value("tunnelBandwidth"), "protocol" to value("tunnelProtocol"))
                }
                observed.size == projects.size
            }
            check(observed.all { it["bandwidth"] == null })
            return observed
        } finally {
            monitor("configure", settings)
        }
    }

    private fun monitor(method: String, args: Map<*, *> = emptyMap<String, Any?>()): Any? {
        val future = java.util.concurrent.CompletableFuture<Any?>()
        manager.monitoring.request(method, args) { it.fold(future::complete, future::completeExceptionally) }
        return future.get(10, TimeUnit.SECONDS)
    }

    private fun signal(name: String, data: JSONObject = JSONObject()) {
        val target = File(targetContext.cacheDir, "tunnel-smoke-$name")
        val temporary = File(targetContext.cacheDir, "tunnel-smoke-writing")
        temporary.writeText(data.toString())
        check(temporary.renameTo(target))
        sendStatus(0, Bundle().apply { putString("phase", name) })
    }

    private fun hostBarrier(name: String, data: JSONObject) {
        signal(name, data)
        val reply = File(targetContext.cacheDir, "tunnel-smoke-$name-ack")
        await("host verification $name", 125_000) { reply.isFile }
    }

    private fun state(id: String) = task {
        manager.list().single { it["id"] == id }.getValue("state")
    }

    private fun tunnel(id: String) = task { manager.tunnels.snapshot(id) }

    private fun <T> task(block: () -> T): T =
        manager.work.submit(Callable { block() }).get(10, TimeUnit.SECONDS)

    private fun await(description: String, timeout: Long, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready()) return
            if (!description.startsWith("cleanup")) {
                check(!File(targetContext.cacheDir, "tunnel-smoke-abort").exists()) { "Host stopped the test." }
            }
            Thread.sleep(250)
        }
        error("Timed out waiting for $description")
    }
}
