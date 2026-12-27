package com.nodehost

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import com.nodehost.monitoring.MonitoringFailure
import com.nodehost.monitoring.NodeTelemetry
import com.nodehost.monitoring.StorageAnalysis
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class MonitoringSmoke(
    private val runner: Instrumentation, private val manager: Manager, private val id: String, private val peer: String,
) {
    private val project = mapOf("projectId" to id)
    private val evidence = linkedMapOf<String, Any?>()

    fun run(): String {
        val saved = map(monitor("status"))
        try {
            check(map(monitor("policy.get", project))["enabled"] == false)
            monitor("configure", mapOf("mode" to "HIGH_REFRESH", "telemetry" to true, "history" to true))
            monitor("visible")
            val modules = File(runner.targetContext.filesDir, "nodehost/projects/$id/source/node_modules/fixture-data")
                .apply { mkdirs() }
            repeat(120) { File(modules, "asset-$it").writeBytes(ByteArray(4096)) }
            storage()
            npm()
            work {
                manager.update(id, mapOf("healthCheck" to mapOf("enabled" to true, "type" to "HTTP", "intervalSeconds" to 2)))
                manager.start(id)
                manager.start(peer)
            }
            val baseline = await("two verified Node processes and telemetry") {
                val rows = rows(map(monitor("snapshot"))["processes"])
                val current = rows.firstOrNull { it["projectId"] == id && it["processType"] == "NODE_SERVER" }
                current?.takeIf {
                    rows.count { row -> row["pid"] != null } >= 2 && metric(it, "nodeHeapUsed") != null &&
                        metric(it, "cpuPercent") != null && metric(it, "healthResponseMs") != null
                }
            }
            val origin = request()
            check(baseline["pid"] == origin.getInt("pid"))
            check(baseline["processGroupId"] == baseline["pid"])
            check(metric(baseline, "networkReceivedBytes") == null)
            val rss = requireNotNull(metric(baseline, "memoryRssBytes"))
            val idle = requireNotNull(metric(baseline, "cpuPercent"))
            val rxBefore = metric(map(monitor("network.snapshot")), "uidReceivedBytes")
            evidence["idleCpuPercent"] = idle
            evidence["baselineRssBytes"] = rss
            evidence["nodeHeapUsedBytes"] = metric(baseline, "nodeHeapUsed")
            evidence["pssQuality"] = metricRow(baseline, "memoryPssBytes")["quality"]
            evidence["pssBytes"] = metric(baseline, "memoryPssBytes")
            evidence["healthResponseMs"] = metric(baseline, "healthResponseMs")
            val device = map(monitor("device.snapshot"))
            evidence["batteryPercent"] = metric(device, "batteryPercent")
            evidence["thermalStatus"] = metricRow(device, "thermalStatus")["value"]
            evidence["transport"] = metricRow(map(monitor("network.snapshot")), "networkTransport")["value"]
            monitor("policy.update", project + mapOf("enabled" to true, "cpuWarningPercent" to 15,
                "sustainedThresholdSeconds" to 3, "consecutiveSamples" to 2, "warningCooldownSeconds" to 30))
            check(request("/memory").getInt("allocated") == 32 * 1024 * 1024)
            val child = request("/child").getInt("child")
            check(child != origin.getInt("pid"))
            request("/cpu")
            val loaded = await("measured CPU and RSS increase") {
                process().takeIf {
                    (metric(it, "cpuPercent") ?: 0.0) >= idle + 10 &&
                        (metric(it, "memoryRssBytes") ?: 0.0) >= rss + 20 * 1048576
                }
            }
            evidence["loadedCpuPercent"] = metric(loaded, "cpuPercent")
            evidence["loadedRssBytes"] = metric(loaded, "memoryRssBytes")
            val eventLoop = await("event loop delay increase") {
                process().takeIf { (metric(it, "nodeEventLoopP99Ms") ?: 0.0) >= 35 }
            }
            evidence["eventLoopP99Ms"] = metric(eventLoop, "nodeEventLoopP99Ms")
            val alert = await("sustained measured CPU alert") {
                rows(monitor("alerts.list", project)).firstOrNull { it["type"] == "HIGH_CPU_USAGE" }
            }
            check(alert["action"] == "NOTIFY" && (alert["durationMs"] as Long) >= 3000)
            check(monitor("alerts.acknowledge", mapOf("alertId" to alert["id"])) == true)
            check(process()["processGeneration"] == baseline["processGeneration"])
            evidence["uidRxDeltaBytes"] = if (rxBefore == null) null
                else metric(map(monitor("network.snapshot")), "uidReceivedBytes")?.minus(rxBefore)
            val stored = rows(monitor("history", project + mapOf("metric" to "cpuPercent", "range" to "LAST_1_MINUTE")))
            check(stored.any { (it["value"] as? Number)?.toDouble()?.let { value -> value > 15 } == true })
            check(stored.any { it["quality"] == "UNAVAILABLE" })
            evidence["retainedCpuPoints"] = stored.size
            check(runCatching { NodeTelemetry.parse("""{"generation":"1","pid":5,"heapUsed":9}""", 2, 5) }.isFailure)
            check(NodeTelemetry.parse("""{"generation":"2","pid":5,"heapUsed":9,"rss":"100"}""", 2, 5) ==
                mapOf("nodeHeapUsed" to 9.0))
            benchmark()
            restart(baseline)
        } finally {
            monitor("configure", saved)
        }
        return JSONObject(evidence).toString()
    }

    private fun storage() {
        val root = File(runner.targetContext.cacheDir, "monitor-scan-$id").canonicalFile.apply { mkdirs() }
        val outside = File(runner.targetContext.cacheDir, "monitor-outside-$id").apply { writeBytes(ByteArray(4096)) }
        try {
            File(root, "small").writeBytes(ByteArray(97))
            Os.symlink(outside.path, File(root, "outside").path)
            Os.symlink(root.path, File(root, "loop").path)
            val scanned = StorageAnalysis.scan(root, emptySet(), emptyMap(), { false }, {})
            check(scanned["totalBytes"] == 97L && scanned["quality"] == "MEASURED") { scanned.toString() }
            check((runCatching { StorageAnalysis.scan(root, emptySet(), emptyMap(), { true }, {}) }
                .exceptionOrNull() as? MonitoringFailure)?.code == "STORAGE_SCAN_CANCELLED")
        } finally {
            File(root, "outside").delete()
            File(root, "loop").delete()
            root.deleteRecursively()
            outside.delete()
        }
        val job = map(monitor("storage.scan"))["jobId"]
        await("managed storage scan") {
            map(monitor("job", mapOf("jobId" to job))).takeIf { it["state"] == "SUCCEEDED" }
        }
        val storage = map(monitor("storage.snapshot"))
        val size = map(map(storage["projects"])[id])["totalBytes"] as Long
        val categories = map(map(map(storage["projects"])[id])["categories"])
        check((categories["nodeModules"] as? Long) == 120 * 4096L)
        check(size > 120 * 4096L)
        evidence["fixtureStorageBytes"] = size
        evidence["storageScanQuality"] = storage["quality"]
    }

    private fun npm() {
        val root = File(runner.targetContext.filesDir, "nodehost/projects/$id/source")
        val saved = File(root, "package.json").readText()
        val manifest = File(root, "package.json")
        val packageData = JSONObject(saved)
        packageData.getJSONObject("scripts").put("preinstall", "node install.cjs")
        manifest.writeText(packageData.toString())
        var operation: String? = null
        try {
            packages("registry.lifecycle", mapOf("trusted" to true, "confirmed" to true))
            val job = map(packages("installAll", mapOf("allowLifecycleScripts" to true)))["jobId"] as String
            operation = job
            val running = await("verified live npm process") {
                rows(map(monitor("snapshot"))["processes"]).firstOrNull {
                    it["operationId"] == job && it["processType"] == "NPM_INSTALL" && it["pid"] != null
                }
            }
            evidence["npmPidObserved"] = running["pid"]
            await("npm complete", 35_000) {
                val state = map(packages("job.status", mapOf("jobId" to job)))["state"]
                check(state !in setOf("FAILED", "CANCELLED", "INTERRUPTED")) { "Disposable npm fixture ended in $state" }
                state?.takeIf { it == "COMPLETED" }
            }
            check(rows(map(monitor("snapshot"))["processes"]).none { it["operationId"] == job })
            operation = null
        } finally {
            operation?.let { runCatching { packages("job.cancel", mapOf("jobId" to it)) } }
        }
    }

    private fun benchmark() {
        fun measure(mode: String): Map<String, Any?> {
            monitor("configure", mapOf("mode" to mode, "history" to false))
            monitor("visible")
            if (mode == "DISABLED") check(rows(map(monitor("snapshot"))["processes"]).isEmpty())
            val measurements = mutableListOf<Double>()
            val costs = mutableListOf<Double>()
            val wall = SystemClock.elapsedRealtime()
            val cpu = android.os.Process.getElapsedCpuTime()
            var lastSample: Any? = null
            repeat(32) {
                val start = SystemClock.elapsedRealtimeNanos()
                request()
                measurements.add((SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                if (mode != "DISABLED") {
                    val status = map(monitor("status"))
                    if (status["timestampMs"] != null && status["timestampMs"] != lastSample) {
                        lastSample = status["timestampMs"]
                        val cost = map(status["overhead"])["collectionThreadCpuMs"] as? Number
                        if (cost != null) costs.add(cost.toDouble())
                    }
                }
                SystemClock.sleep(200)
            }
            return mapOf("requests" to measurements.size, "medianHttpMs" to measurements.sorted()[measurements.size / 2],
                "p95HttpMs" to measurements.sorted()[30], "appCpuMs" to android.os.Process.getElapsedCpuTime() - cpu,
                "wallMs" to SystemClock.elapsedRealtime() - wall,
                "samplingThreadCpuMs" to costs)
        }
        evidence["benchmarkDisabled"] = measure("DISABLED")
        evidence["benchmarkHighRefresh"] = measure("HIGH_REFRESH")
        monitor("configure", mapOf("history" to true))
    }

    private fun restart(baseline: Map<*, *>) {
        monitor("visible")
        monitor("policy.update", project + mapOf("enabled" to true, "rssWarningMiB" to 16,
            "onExcessiveMemory" to "RESTART_SERVER", "onExcessiveCpu" to "DISABLED", "maximumRestarts" to 1,
            "warningCooldownSeconds" to 30, "sustainedThresholdSeconds" to 3, "consecutiveSamples" to 2))
        val replaced = await("resource restart produces new generation", 18_000) {
            process().takeIf { it["pid"] != null && it["processGeneration"] != baseline["processGeneration"] }
        }
        check(replaced["pid"] != baseline["pid"])
        val next = replaced["processGeneration"]
        SystemClock.sleep(5000)
        check(process()["processGeneration"] == next)
        val runs = work { manager.getHistory(id, 10) }
        check(runs.any { it["reason"] == "HIGH_MEMORY_USAGE" })
        work { manager.stop(id) }
        await("manual stop and no remaining process") {
            true.takeIf { process().isEmpty() && work {
                manager.list().first { it["id"] == id }["state"] == "STOPPED"
            } }
        }
        evidence["resourceRestart"] = true
        evidence["manualStop"] = true
    }

    private fun request(path: String = "/"): JSONObject {
        val conn = URL("http://127.0.0.1:19370$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally { conn.disconnect() }
    }

    private fun process() = rows(map(monitor("projectSnapshot", project))["processes"])
        .firstOrNull { it["processType"] == "NODE_SERVER" }.orEmpty()

    private fun metricRow(row: Map<*, *>, name: String) = map(map(row["metrics"])[name])
    private fun metric(row: Map<*, *>, name: String) = (metricRow(row, name)["value"] as? Number)?.toDouble()
    private fun map(value: Any?) = value as? Map<*, *> ?: emptyMap<Any, Any>()
    private fun rows(value: Any?) = (value as? List<*>).orEmpty().map(::map)
    private fun <T> work(body: () -> T): T = manager.work.submit(Callable(body)).get(12, TimeUnit.SECONDS)

    private fun monitor(method: String, args: Map<*, *> = emptyMap<String, Any?>()): Any? {
        val future = CompletableFuture<Any?>()
        manager.monitoring.request(method, args) { it.fold(future::complete, future::completeExceptionally) }
        return future.get(12, TimeUnit.SECONDS)
    }

    private fun packages(method: String, args: Map<String, Any?>): Any? {
        val future = CompletableFuture<Any?>()
        work {
            runCatching { manager.packageCommand(method, id, args) { it.fold(future::complete, future::completeExceptionally) } }
                .onFailure { future.completeExceptionally(it) }
        }
        return future.get(30, TimeUnit.SECONDS)
    }

    private fun <T : Any> await(description: String, timeout: Long = 16_000, body: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            body()?.let { return it }
            monitor("visible")
            SystemClock.sleep(220)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Timed out awaiting $description. Last evidence: ${JSONObject(evidence)}. Current: ${map(monitor("projectSnapshot", project))["processes"]}")
    }

    companion object {
        fun historyRetention(context: android.content.Context) {
            val store = androidx.room.Room.inMemoryDatabaseBuilder(context, Store::class.java).build()
            try {
                val repo = com.nodehost.monitoring.MetricsRepository(store)
                val now = 10 * 86_400_000L
                val role = "APPLICATION_UID"
                val measured = com.nodehost.monitoring.Metric(4.0, "bytes_per_second", "ANDROID_TRAFFIC_STATS_UID")
                val unavailable = measured.copy(value = null, quality = "UNAVAILABLE", reason = "VALID_DELTA_REQUIRED")
                val name = "uidUploadRate"
                for (daysAgo in listOf(0L, 2, 6, 8)) {
                    val sampleAt = now - daysAgo * 86_400_000
                    repo.record("", 0, role, sampleAt - 2000, mapOf(name to measured))
                    repo.record("", 0, role, sampleAt - 1000, mapOf(name to unavailable))
                }
                repo.flush(60_000, now, 7, 3000, force = true)
                fun tier(number: Int) = repo.dao.history(number, 0, null, name, true, role, 50)
                check(tier(0).size == 2 && tier(1).size == 2 && tier(2).size == 6)
                check(tier(2).sumOf { row -> row.count } == 3 && tier(2).sumOf { row -> row.missing } == 3)
                repo.dao.alert(com.nodehost.monitoring.ResourceAlert("fixture-alert", "", null, "TEST", "WARNING",
                    1.0, 1.0, 0, now, "ACTIVE", "Synthetic monitoring assertion", "NOTIFY"))
                store.projects().put(ProjectRow("fixture-history", """{"name":"Synthetic retention project"}"""))
                repo.clear()
                check(tier(2).isEmpty())
                check(store.projects().get("fixture-history") != null && repo.dao.alerts(null).size == 1)
            } finally {
                store.close()
            }
        }
    }
}
