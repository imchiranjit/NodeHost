package com.nodehost.monitoring

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Debug
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.nodehost.EventStream
import com.nodehost.Store
import com.nodehost.toMap
import org.json.JSONObject
import java.io.File
import java.io.Writer
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class SamplingMode { DISABLED, LOW_POWER, BALANCED, HIGH_REFRESH }

internal data class MonitoringPreferences(
    val mode: SamplingMode = SamplingMode.BALANCED, val foregroundSeconds: Int = 4, val backgroundSeconds: Int = 20,
    val telemetry: Boolean = false, val history: Boolean = true, val retentionDays: Int = 7,
    val maximumRows: Int = 30_000, val notifications: Boolean = false, val storageScanMinutes: Int = 30,
    val cpuNormalization: CpuNormalization = CpuNormalization.SINGLE_CORE,
) {
    fun wire(): Map<String, Any?> = mapOf("mode" to mode.name, "foregroundSeconds" to foregroundSeconds,
        "backgroundSeconds" to backgroundSeconds, "telemetry" to telemetry, "history" to history,
        "retentionDays" to retentionDays, "maximumRows" to maximumRows, "notifications" to notifications,
        "storageScanMinutes" to storageScanMinutes, "cpuNormalization" to cpuNormalization.name)

    fun changed(args: Map<*, *>) = MonitoringPreferences(
        enumArgument(args, "mode", mode), intArgument(args, "foregroundSeconds", foregroundSeconds, 1..30),
        intArgument(args, "backgroundSeconds", backgroundSeconds, 15..300), boolArgument(args, "telemetry", telemetry),
        boolArgument(args, "history", history), intArgument(args, "retentionDays", retentionDays, 1..7),
        intArgument(args, "maximumRows", maximumRows, 3000..90_000), boolArgument(args, "notifications", notifications),
        intArgument(args, "storageScanMinutes", storageScanMinutes, 10..1440), enumArgument(args, "cpuNormalization", cpuNormalization),
    )
}

internal class MonitoringManager(
    private val context: Context, private val base: File, store: Store, private val events: EventStream,
    private val enforcement: (ProcessReading, ResourcePolicy, PolicyAction, String, (Boolean) -> Unit) -> Unit,
) {
    private val preferences = context.getSharedPreferences("resource_monitoring", Context.MODE_PRIVATE)
    @Volatile var settings = runCatching {
        MonitoringPreferences().changed(JSONObject(preferences.getString("preferences", "{}")!!).toMap())
    }.getOrDefault(MonitoringPreferences())
        private set
    private val repository = MetricsRepository(store)
    private val dao = repository.dao
    private val coreCount = runCatching { Os.sysconf(OsConstants._SC_NPROCESSORS_ONLN).toInt() }.getOrDefault(0)
        .takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private val collector = ProcessMetricsCollector(coreCount)
    private val device = DeviceMetrics(context, coreCount)
    private val worker = executor("nodehost-monitor", 16)
    private val jobs = executor("nodehost-monitor-files", 2)
    private val pending = AtomicBoolean()
    private var next = 0L // Supervisor thread.
    @Volatile private var visibleUntil = 0L
    @Volatile private var latest: List<ProcessReading> = emptyList()
    @Volatile private var deviceSnapshot = emptyMap<String, Any?>()
    @Volatile private var networkSnapshot = emptyMap<String, Any?>()
    @Volatile private var lastSample = 0L
    @Volatile private var cost = emptyMap<String, Any>()
    @Volatile private var storageSnapshot: Map<String, Any?>? = null
    @Volatile private var storageInvalidated = 0L
    @Volatile private var scan: Job? = null
    @Volatile private var export: Job? = null
    private val completedJobs = linkedMapOf<String, Map<String, Any?>>()
    private val thresholds = mutableMapOf<String, ThresholdState>()
    private val deviceAlertTimes = mutableMapOf<String, Long>()
    private val tunnelCache = mutableMapOf<String, Pair<Long, Map<String, Metric>>>()
    private var deviceAt = 0L
    private var sampledSettings: MonitoringPreferences? = null

    private data class Job(val id: String = UUID.randomUUID().toString(), val cancelled: AtomicBoolean = AtomicBoolean())

    fun policy(id: String): ResourcePolicy = runCatching {
        ResourcePolicy.parse(JSONObject(preferences.getString("project:$id", null) ?: "{}").toMap(), defaultPolicy())
    }.getOrDefault(defaultPolicy())

    private fun defaultPolicy() = runCatching {
        ResourcePolicy.parse(JSONObject(preferences.getString("defaultPolicy", "{}")!!).toMap())
            .copy(enabled = false, nodeHeapLimitMiB = null)
    }.getOrDefault(ResourcePolicy())

    fun invalidateStorage() { storageInvalidated = System.currentTimeMillis() }

    fun removeProject(id: String) {
        preferences.edit().remove("project:$id").apply()
        invalidateStorage()
        submit({}, { repository.remove(id) })
    }

    fun tick(now: Long, active: Boolean, targets: () -> List<ProcessTarget>) {
        val config = settings
        if (config.mode == SamplingMode.DISABLED || now < next || !pending.compareAndSet(false, true)) return
        val foreground = now < visibleUntil && device.interactive()
        if (!active && !foreground) {
            next = now + 1000
            pending.set(false)
            return
        }
        val processes = targets()
        val interval = when {
            config.mode == SamplingMode.LOW_POWER -> maxOf(20, if (foreground) config.foregroundSeconds else config.backgroundSeconds)
            !foreground || device.constrained() -> config.backgroundSeconds
            config.mode == SamplingMode.HIGH_REFRESH -> 1
            else -> config.foregroundSeconds
        }.coerceAtLeast(if (processes.size >= 8) 5 else 1) * 1000L
        next = now + interval
        submit({ pending.set(false) }) {
            try { if (settings == config) sample(processes, interval, foreground, config) }
            finally { pending.set(false) }
        }
    }

    private fun sample(targets: List<ProcessTarget>, interval: Long, foreground: Boolean, config: MonitoringPreferences) {
        val start = SystemClock.elapsedRealtime()
        val threadStart = Debug.threadCpuTimeNanos()
        val wall = System.currentTimeMillis()
        if (sampledSettings != config) {
            collector.retain(emptySet())
            device.reset()
            thresholds.clear()
            deviceAt = 0
            sampledSettings = config
        }
        val keys = targets.mapTo(hashSetOf()) { it.owned.key }
        collector.retain(keys)
        thresholds.keys.retainAll(keys.flatMap { listOf("$it/cpu", "$it/rss") }.toSet())
        tunnelCache.keys.retainAll(keys)
        val readings = targets.mapNotNull { target ->
            val reading = collector.sample(target, wall, start, foreground) ?: return@mapNotNull null
            if (target.owned.role != ProcessRole.CLOUDFLARED) return@mapNotNull reading
            val cached = tunnelCache[target.owned.key]
            val maxAge = if (foreground) 8_000L else 30_000L
            val metrics = if (cached == null || start - cached.first >= maxAge) {
                TunnelMetrics.scrape(target).also { tunnelCache[target.owned.key] = start to it }
            } else cached.second.mapValues { (_, metric) ->
                if (metric.value == null) metric else metric.copy(quality = "STALE", reason = "LOW_FREQUENCY_SAMPLE")
            }
            val protocol = target.tunnelProtocol
            reading.copy(metrics = reading.metrics + metrics + ("tunnelProtocol" to Metric(
                protocol, "state", "CLOUDFLARED_CONNECTOR_STATE",
                if (protocol == null) "UNAVAILABLE" else if (target.state == "CONNECTED") "SELF_REPORTED" else "STALE",
            )))
        }.filter { it.target.owned.process.isAlive }
        val network = device.network(start)
        val refreshedDevice = if (start - deviceAt >= 15_000 || deviceAt == 0L) device.device() else null
        if (settings != config) return
        networkSnapshot = deviceWire(network, wall, start, "APPLICATION_UID")
        if (refreshedDevice != null) {
            deviceSnapshot = deviceWire(refreshedDevice, wall, start, "ANDROID_DEVICE")
            deviceAt = start
        }
        latest = readings
        lastSample = wall
        val duration = SystemClock.elapsedRealtime() - start
        cost = mapOf("collectionWallMs" to duration, "collectionThreadCpuMs" to
            (Debug.threadCpuTimeNanos() - threadStart).coerceAtLeast(0) / 1_000_000.0, "intervalMs" to interval,
            "sampledProcesses" to readings.size)
        if (config.history) {
            readings.forEach { row ->
                val owned = row.target.owned
                repository.record(owned.project, owned.generation, owned.role.name, wall, row.metrics)
            }
            repository.record("", 0, "APPLICATION_UID", wall, network)
            refreshedDevice?.let { repository.record("", 0, "ANDROID_DEVICE", wall, it) }
            repository.flush(start, wall, config.retentionDays, config.maximumRows)
        }
        readings.forEach { evaluate(it, interval) }
        refreshedDevice?.let { deviceAlerts(it, start, wall) }
        events.emit("monitoring.sampleBatch", payload = mapOf("timestampMs" to wall, "processCount" to readings.size))
    }

    private fun deviceWire(metrics: Map<String, Metric>, wall: Long, elapsed: Long, scope: String) = mapOf(
        "scope" to scope, "timestampMs" to wall, "timestamp" to Instant.ofEpochMilli(wall).toString(),
        "elapsedRealtimeMs" to elapsed, "metrics" to metrics.mapValues { it.value.wire() },
    )

    private fun evaluate(row: ProcessReading, interval: Long) {
        val owned = row.target.owned
        if (owned.role !in setOf(ProcessRole.NODE_SERVER, ProcessRole.NPM_SCRIPT)) return
        val policy = policy(owned.project)
        if (!policy.enabled || row.identity == null || row.target.state !in setOf("RUNNING", "UNHEALTHY")) {
            thresholds.remove("${owned.key}/cpu")
            thresholds.remove("${owned.key}/rss")
            return
        }
        val cpuName = if (policy.cpuNormalization == CpuNormalization.SINGLE_CORE) "cpuPercent" else "cpuCapacityPercent"
        fun threshold(key: String, type: String, metric: String, limit: Double, action: PolicyAction, recommendation: String) {
            if (action == PolicyAction.DISABLED) {
                thresholds.remove("${owned.key}/$key")
                return
            }
            val value = row.metrics[metric]?.takeIf { it.quality == "MEASURED" }?.value as? Number
            val state = thresholds.getOrPut("${owned.key}/$key") { ThresholdState() }
            val duration = state.update(value?.toDouble(), limit, row.elapsed, interval * 2 + 1000,
                policy.sustainedThresholdSeconds * 1000L, policy.consecutiveSamples, policy.warningCooldownSeconds * 1000L) ?: return
            val alert = ResourceAlert(UUID.randomUUID().toString(), owned.project, owned.generation, type, "WARNING",
                value?.toDouble(), limit, duration, row.time, "ACTIVE", recommendation, action.name)
            if (action == PolicyAction.NOTIFY) publishAlert(alert)
            else enforcement(row, policy, action, type) { applied ->
                submit({}, { publishAlert(alert.copy(action = if (applied) action.name else "NOTIFY")) })
            }
        }
        threshold("cpu", "HIGH_CPU_USAGE", cpuName, policy.cpuWarningPercent.toDouble(), policy.onExcessiveCpu,
            "Inspect the process workload and CPU history.")
        threshold("rss", "HIGH_MEMORY_USAGE", "memoryRssBytes", policy.rssWarningMiB * 1048576.0, policy.onExcessiveMemory,
            "Inspect process RSS and the application's memory usage.")
    }

    private fun deviceAlerts(metrics: Map<String, Metric>, elapsed: Long, wall: Long) {
        fun alert(type: String, value: Double?, limit: Double?, recommendation: String) {
            if (deviceAlertTimes[type]?.let { elapsed - it < 900_000 } == true) return
            deviceAlertTimes[type] = elapsed
            publishAlert(ResourceAlert(UUID.randomUUID().toString(), "", null, type, "WARNING", value, limit,
                0, wall, "ACTIVE", recommendation, "NOTIFY"))
        }
        val battery = (metrics["batteryPercent"]?.value as? Number)?.toDouble()
        if (battery != null && battery <= 15 && metrics["chargingSource"]?.value == "UNPLUGGED") {
            alert("LOW_BATTERY", battery, 15.0, "Connect the device to power.")
        }
        if (metrics["lowMemory"]?.value == true) alert("DEVICE_MEMORY_PRESSURE", null, null, "Review running workloads.")
        val free = (metrics["availableDiskBytes"]?.value as? Number)?.toDouble()
        if (free != null && free < 256 * 1048576.0) alert("LOW_STORAGE", free, 256 * 1048576.0, "Review Storage analysis.")
        when (metrics["thermalStatus"]?.value) {
            "MODERATE" -> alert("THERMAL_PRESSURE", null, null, "Reduce device workload and allow cooling.")
            "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN" ->
                alert("SEVERE_THERMAL_STATUS", null, null, "Reduce device workload and allow cooling.")
        }
    }

    private fun publishAlert(alert: ResourceAlert) {
        if (alert.project.isNotEmpty() && !dao.projectExists(alert.project)) return
        dao.alert(alert)
        dao.capAlerts()
        events.emit("monitoring.alert", alert.project.ifEmpty { null }, alert.generation, alert.wire())
        if (!settings.notifications ||
            android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("resource_alerts", "Resource alerts", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(alert.type, 603, Notification.Builder(context, "resource_alerts")
            .setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle(alert.type.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() })
            .setContentText(alert.recommendation).setAutoCancel(true).build())
    }

    fun request(method: String, args: Map<*, *>, complete: (Result<Any?>) -> Unit) {
        submit({ complete(Result.failure(it)) }) { complete(runCatching { command(method, args) }) }
    }

    private fun command(method: String, args: Map<*, *>): Any? {
        val project = project(args)
        return when (method) {
            "status" -> status()
            "start", "stop", "configure" -> {
                val old = settings
                settings = when (method) {
                    "start" -> old.copy(mode = if (old.mode == SamplingMode.DISABLED) SamplingMode.BALANCED else old.mode)
                    "stop" -> old.copy(mode = SamplingMode.DISABLED)
                    else -> if (args["reset"] == true) MonitoringPreferences() else old.changed(args)
                }
                if (old.history && (!settings.history || settings.mode == SamplingMode.DISABLED ||
                        old.retentionDays != settings.retentionDays || old.maximumRows != settings.maximumRows)) flush()
                if (settings.mode == SamplingMode.DISABLED || old.telemetry && !settings.telemetry) {
                    val directory = File(base, "monitor-telemetry")
                    if (directory.canonicalFile == directory.absoluteFile)
                        directory.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9]+\\.json\\.active")) }
                            .forEach { it.delete() }
                }
                if (settings.mode == SamplingMode.DISABLED) {
                    latest = emptyList()
                    networkSnapshot = emptyMap()
                    deviceSnapshot = emptyMap()
                    collector.retain(emptySet())
                    device.reset()
                    thresholds.clear()
                    tunnelCache.clear()
                    sampledSettings = null
                    lastSample = 0
                    cost = emptyMap()
                }
                preferences.edit().putString("preferences", JSONObject(settings.wire()).toString()).apply()
                status()
            }
            "visible" -> {
                visibleUntil = if (boolArgument(args, "visible", true)) SystemClock.elapsedRealtime() + 30_000 else 0
                true
            }
            "snapshot", "projectSnapshot", "processSnapshot", "tunnel.snapshot" -> {
                if (method == "projectSnapshot") require(project != null)
                val generation = if (method == "processSnapshot") requireNotNull((args["generation"] as? Number)?.toLong()) else null
                val rows = latest.filter { row ->
                    val owned = row.target.owned
                    owned.process.isAlive && (project == null || project == owned.project) &&
                        (generation == null || generation == owned.generation) &&
                        (method != "tunnel.snapshot" || owned.role == ProcessRole.CLOUDFLARED)
                }
                if (method == "processSnapshot" && rows.isEmpty()) throw MonitoringFailure("PROCESS_NOT_FOUND", "The process generation is no longer active.")
                status() + mapOf("processes" to rows.map(ProcessReading::wire), "device" to deviceSnapshot,
                    "network" to networkSnapshot, "storage" to storageWire())
            }
            "device.snapshot" -> deviceSnapshot
            "network.snapshot" -> networkSnapshot
            "history" -> history(args, project)
            "clearHistory" -> {
                require(boolArgument(args, "confirmed", false))
                repository.clear()
                invalidateStorage()
                events.emit("monitoring.historyCleared")
                true
            }
            "storage.snapshot" -> storageWire()
            "storage.scan" -> startScan()
            "storage.cancel" -> {
                val job = jobId(args)
                scan?.takeIf { it.id == job }?.let { it.cancelled.set(true); true } ?: false
            }
            "job" -> {
                val id = jobId(args)
                if (scan?.id == id || export?.id == id) mapOf("jobId" to id, "state" to "RUNNING")
                else synchronized(completedJobs) { completedJobs[id] } ?: throw MonitoringFailure("MONITORING_JOB_NOT_FOUND", "Monitoring job has ended.")
            }
            "export" -> startExport(args, project)
            "policy.get" -> (project?.let(::policy) ?: defaultPolicy()).wire()
            "policy.update" -> {
                val policy = ResourcePolicy.parse(args, project?.let(::policy) ?: defaultPolicy())
                if (project == null) require(!policy.enabled && policy.nodeHeapLimitMiB == null &&
                    policy.onExcessiveCpu in setOf(PolicyAction.NOTIFY, PolicyAction.DISABLED) &&
                    policy.onExcessiveMemory in setOf(PolicyAction.NOTIFY, PolicyAction.DISABLED))
                preferences.edit().putString(project?.let { "project:$it" } ?: "defaultPolicy", JSONObject(policy.wire()).toString()).apply()
                thresholds.clear()
                events.emit("monitoring.policyChanged", project)
                policy.wire()
            }
            "policy.remove" -> {
                preferences.edit().remove(project?.let { "project:$it" } ?: "defaultPolicy").apply()
                thresholds.clear()
                events.emit("monitoring.policyChanged", project)
                true
            }
            "alerts.list" -> dao.alerts(project).map(ResourceAlert::wire)
            "alerts.acknowledge", "alerts.dismiss" ->
                dao.alertStatus(jobId(args, "alertId"), if (method.endsWith("dismiss")) "DISMISSED" else "ACKNOWLEDGED") > 0
            "alerts.clear" -> { require(boolArgument(args, "confirmed", false)); dao.clearAlerts(project); true }
            else -> throw MonitoringFailure("MONITORING_UNAVAILABLE", "Unknown monitoring operation.")
        }
    }

    private fun status() = settings.wire() + mapOf("timestampMs" to lastSample.takeIf { it > 0 }, "overhead" to cost)

    private fun storageWire() = storageSnapshot?.let {
        it + ("stale" to ((it["scannedAtMs"] as Long) < storageInvalidated ||
            System.currentTimeMillis() - (it["scannedAtMs"] as Long) > settings.storageScanMinutes * 60_000L))
    }

    private fun startScan(): Map<String, String> {
        scan?.let { return mapOf("jobId" to it.id) }
        val ids = base.resolve("projects").list().orEmpty().filter { it.length <= 80 && dao.projectExists(it) }.toSet()
        val task = Job()
        scan = task
        try {
            jobs.execute {
                val outcome = runCatching {
                    val db = context.getDatabasePath("nodehost.db")
                    val native = File(context.applicationInfo.nativeLibraryDir)
                    val extras = listOf(db, File(db.path + "-wal"), File(db.path + "-shm"))
                        .associateWith { "databaseIncludingMonitoring" } +
                        listOf("libnode_exec.so", "libcloudflared_exec.so", "libnh_launch.so")
                            .associate { File(native, it) to "runtimeAssets" }
                    val started = System.currentTimeMillis()
                    val result = StorageAnalysis.scan(base, ids, extras, task.cancelled::get) { entries ->
                        events.emit("monitoring.storageProgress", payload = mapOf("jobId" to task.id, "entries" to entries))
                    }
                    if (task.cancelled.get()) throw MonitoringFailure("STORAGE_SCAN_CANCELLED", "Storage scan cancelled.")
                    storageSnapshot = result + ("scannedAtMs" to started)
                }
                finish(task, "monitoring.storageCompleted", outcome)
                scan = null
            }
        } catch (e: RejectedExecutionException) {
            scan = null
            throw e
        }
        return mapOf("jobId" to task.id)
    }

    private data class Query(val project: String?, val metric: String?, val role: String?, val device: Boolean,
                             val since: Long, val tier: Int, val aggregation: String, val limit: Int)
    private fun query(args: Map<*, *>, project: String?): Query {
        val range = (args["range"] ?: "LAST_15_MINUTES") as? String
        val minutes = requireNotNull(ranges[range]) { "Invalid history range." }
        val aggregation = (args["aggregation"] ?: "AVERAGE") as? String
        require(aggregation in setOf("AVERAGE", "MINIMUM", "MAXIMUM"))
        val metric = args["metric"]?.let { require(it is String && it in MetricsRepository.historical); it }
        val role = args["role"]?.let { require(it is String && it in roles); it }
        val tier = when {
            minutes > 1440 -> 2
            minutes > 60 -> 1
            else -> 0
        }
        val now = System.currentTimeMillis()
        val start = now - minutes * 60_000L
        val bucket = when (tier) { 2 -> 900_000L; 1 -> 60_000L; else -> 1L }
        return Query(project, metric, role, boolArgument(args, "includeDevice", project == null),
            start / bucket * bucket, tier, requireNotNull(aggregation), intArgument(args, "maximumPoints", 300, 1..500))
    }

    private fun history(args: Map<*, *>, project: String?): List<Map<String, Any?>> {
        val query = query(args, project)
        val rows = with(query) {
            val persisted = dao.history(tier, since, this.project, metric, device, role, limit)
            if (tier == 0) persisted + repository.pending(since, this.project, metric, device, role) else persisted
        }
        return rows.sortedByDescending { it.time }.take(query.limit).asReversed()
            .map { MetricsRepository.wire(it, query.aggregation) }
    }

    private fun startExport(args: Map<*, *>, project: String?): Map<String, String> {
        require(export == null) { "An export is already running." }
        val format = args["format"] as? String
        require(format in setOf("CSV", "JSON"))
        val uri = Uri.parse(requireNotNull(args["uri"] as? String))
        require(uri.scheme == "content")
        val query = query(args, project)
        if (settings.history) flush()
        val task = Job()
        export = task
        try {
            jobs.execute {
                val outcome = runCatching {
                    context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use { writer ->
                        writeExport(writer, query, format == "CSV")
                    } ?: throw MonitoringFailure("MONITORING_EXPORT_FAILED", "Could not open the selected document.")
                }
                finish(task, "monitoring.exportCompleted", outcome, "MONITORING_EXPORT_FAILED")
                export = null
            }
        } catch (e: RejectedExecutionException) {
            export = null
            throw e
        }
        return mapOf("jobId" to task.id)
    }

    private fun writeExport(writer: Writer, query: Query, csv: Boolean) {
        val headers = listOf("projectId", "processGeneration", "processType", "metric", "timestampMs",
            "source", "quality", "unit", "min", "max", "average", "value", "validCount", "missingCount")
        if (csv) writer.appendLine(headers.joinToString(",")) else writer.append("[")
        var offset = 0
        do {
            val rows = with(query) { dao.history(tier, since, project, metric, device, role, 256, offset) }
            rows.forEachIndexed { index, row ->
                val wire = MetricsRepository.wire(row, query.aggregation)
                if (csv) writer.appendLine(headers.joinToString(",") { column ->
                    val value = wire[column]?.toString().orEmpty()
                    "\"${value.replace("\"", "\"\"")}\""
                }) else {
                    if (offset + index > 0) writer.append(',')
                    writer.append(JSONObject(wire.mapValues { it.value ?: JSONObject.NULL }).toString())
                }
            }
            offset += rows.size
        } while (rows.size == 256 && offset < 90_000)
        if (!csv) writer.append("]")
    }

    private fun finish(job: Job, event: String, result: Result<Unit>, failureCode: String = "MONITORING_UNAVAILABLE") {
        val error = result.exceptionOrNull()
        val payload = mapOf("jobId" to job.id, "state" to if (error == null) "SUCCEEDED"
            else if (job.cancelled.get()) "CANCELLED" else "FAILED",
            "errorCode" to error?.let { (it as? MonitoringFailure)?.code ?: failureCode })
        synchronized(completedJobs) {
            completedJobs[job.id] = payload
            while (completedJobs.size > 12) completedJobs.remove(completedJobs.keys.first())
        }
        events.emit(event, payload = payload)
    }

    private fun flush() = repository.flush(SystemClock.elapsedRealtime(), System.currentTimeMillis(),
        settings.retentionDays, settings.maximumRows, true)

    private fun project(args: Map<*, *>): String? {
        if ("projectId" !in args || args["projectId"] == null) return null
        val id = args["projectId"] as? String
        require(id != null && id.matches(idPattern) && dao.projectExists(id)) { "Unknown project." }
        return id
    }

    private fun jobId(args: Map<*, *>, key: String = "jobId"): String {
        val id = args[key] as? String
        require(id != null && id.matches(idPattern))
        return id
    }

    private fun submit(rejected: (Throwable) -> Unit, task: () -> Unit) {
        try {
            worker.execute {
                try { task() } catch (e: Exception) { android.util.Log.w("NodeHostMonitoring", "Monitoring task failed", e) }
            }
        } catch (_: RejectedExecutionException) {
            rejected(MonitoringFailure("MONITORING_UNAVAILABLE", "Monitoring is busy. Try again."))
        }
    }

    companion object {
        private val idPattern = Regex("[a-zA-Z0-9-]{1,80}")
        private val roles = ProcessRole.entries.map { it.name }.toSet() + setOf("ANDROID_DEVICE", "APPLICATION_UID")
        private val ranges = mapOf("LAST_1_MINUTE" to 1, "LAST_5_MINUTES" to 5, "LAST_15_MINUTES" to 15,
            "LAST_1_HOUR" to 60, "LAST_24_HOURS" to 1440, "LAST_7_DAYS" to 10080)
        private fun executor(name: String, capacity: Int) = ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            ArrayBlockingQueue(capacity), { runnable -> Thread(runnable, name) })
    }
}
