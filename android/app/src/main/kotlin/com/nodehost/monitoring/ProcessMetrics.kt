package com.nodehost.monitoring

import android.os.Process as AndroidProcess
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.time.Instant

internal data class ProcStat(
    val pid: Int, val state: String, val parent: Int, val group: Int,
    val startTicks: Long, val userTicks: Long, val systemTicks: Long, val threads: Int,
) {
    companion object {
        private val whitespace = Regex("\\s+")
        fun parse(text: String): ProcStat? = runCatching {
            val end = text.lastIndexOf(") ")
            require(end > 0)
            val pid = text.substringBefore(' ').toInt()
            val fields = text.substring(end + 2).trim().split(whitespace)
            ProcStat(pid, fields[0], fields[1].toInt(), fields[2].toInt(), fields[19].toLong(),
                fields[11].toLong(), fields[12].toLong(), fields[17].toInt())
        }.getOrNull()
    }
}

internal object ProcReader {
    private val whitespace = Regex("\\s+")
    private val statusKeys = setOf("Uid", "VmRSS", "VmSize", "VmSwap", "VmHWM", "Pss")
    fun stat(pid: Int): ProcStat? = read(pid, "stat")?.let(ProcStat::parse)?.takeIf { it.pid == pid }
    fun status(pid: Int) = fields(pid, "status")
    fun fields(pid: Int, file: String): Map<String, String> = read(pid, file)?.lineSequence()
        ?.mapNotNull { line ->
            val key = line.substringBefore(':')
            if (key in statusKeys) key to line.substringAfter(':').trim() else null
        }?.toMap().orEmpty()
    private fun read(pid: Int, name: String): String? = runCatching {
        File("/proc/$pid/$name").bufferedReader().use { reader ->
            val bytes = CharArray(if (name == "stat") 2048 else 8192)
            var size = 0
            while (size < bytes.size) {
                val count = reader.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size > 0 && size < bytes.size) String(bytes, 0, size) else null
        }
    }.getOrNull()

    fun groupChildren(root: ProcStat): List<ProcStat>? {
        val seen = hashSetOf(root.pid)
        val pending = ArrayDeque(listOf(root))
        val result = mutableListOf<ProcStat>()
        var accessible = false
        while (pending.isNotEmpty() && seen.size <= 24) {
            val process = pending.removeFirst()
            val ids = runCatching { File("/proc/${process.pid}/task").list().orEmpty()
                .mapNotNull(String::toIntOrNull).sorted().take(16) }.getOrDefault(emptyList())
            for (tid in ids) {
                val path = "/proc/${process.pid}/task/$tid/children"
                val children = runCatching { File(path).reader().use { input ->
                    val buffer = CharArray(2048)
                    val length = input.read(buffer)
                    if (length < 0) "" else String(buffer, 0, length)
                } }.getOrNull() ?: continue
                accessible = true
                for (pid in children.trim().split(whitespace).mapNotNull(String::toIntOrNull)) {
                    if (pid <= 1 || seen.size >= 24 || !seen.add(pid)) continue
                    val child = stat(pid) ?: continue
                    if (child.parent == process.pid && child.group == root.group && child.state !in setOf("Z", "X") &&
                        owned(status(pid)) && stat(pid)?.startTicks == child.startTicks) {
                        result.add(child)
                        pending.add(child)
                    }
                }
            }
        }
        return result.takeIf { accessible }
    }

    fun kib(fields: Map<String, String>, key: String): Long? {
        val raw = fields[key]?.split(whitespace) ?: return null
        return raw.firstOrNull()?.toLongOrNull()?.takeIf {
            raw.getOrNull(1) == "kB" && it in 0..Long.MAX_VALUE / 1024
        }?.times(1024)
    }

    fun owned(status: Map<String, String>): Boolean =
        status["Uid"]?.split(whitespace)?.take(2)?.map(String::toIntOrNull)
            ?.let { it.size == 2 && it.all { uid -> uid == AndroidProcess.myUid() } } == true
}

internal enum class ProcessRole {
    NODE_SERVER, NPM_INSTALL, NPM_SCRIPT, CLOUDFLARED, NATIVE_LAUNCHER, INTERACTIVE_TERMINAL, GIT_OPERATION,
    FFMPEG_JOB, FFPROBE_JOB, MEDIA_STREAMING,
}

internal data class ProcessIdentity(val launcher: ProcStat, val child: ProcStat) {
    fun matches(parent: ProcStat, current: ProcStat): Boolean =
        parent.pid == launcher.pid && parent.startTicks == launcher.startTicks &&
            current.pid == child.pid && current.startTicks == child.startTicks &&
            current.parent == parent.pid && current.group == child.pid &&
            current.state !in setOf("Z", "X") && parent.state !in setOf("Z", "X")
}

internal class MonitoredProcess(
    val project: String, val generation: Long, val role: ProcessRole, val process: Process,
    val started: Long, val operationId: String? = null, val telemetry: File? = null,
) {
    val key = "$project/${role.name}/$generation"
    private var launcher: ProcStat? = null
    private var remainingRecords = 2
    @Volatile var identity: ProcessIdentity? = null
        private set

    /** Only the initial launcher records can establish identity. */
    @Synchronized fun accept(line: String): Boolean {
        if (remainingRecords == 0) return false
        if (remainingRecords-- == 2) {
            val launcherPid = marker(line, "NODEHOST_LAUNCHER_PID=")
            if (launcherPid == null) {
                remainingRecords = 0
                return false
            }
            launcher = ProcReader.stat(launcherPid)?.takeIf { it.parent == AndroidProcess.myPid() && process.isAlive }
            return true
        }
        val pid = marker(line, "NODEHOST_CHILD_PID=") ?: return false
        val parent = launcher ?: return true
        val child = ProcReader.stat(pid) ?: return true
        val candidate = ProcessIdentity(parent, child)
        if (process.isAlive && candidate.matches(parent, child) && ProcReader.owned(ProcReader.status(pid))) {
            identity = candidate
        }
        return true
    }

    private fun marker(line: String, prefix: String) =
        line.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()?.takeIf { it > 1 }
}

internal data class Metric(
    val value: Any?, val unit: String, val source: String,
    val quality: String = if (value == null) "UNAVAILABLE" else "MEASURED",
    val reason: String? = if (value == null) "NOT_AVAILABLE" else null,
) {
    fun wire() = mapOf("value" to value, "unit" to unit, "source" to source, "quality" to quality, "reason" to reason)
}

internal data class ProcessTarget(
    val owned: MonitoredProcess, val name: String, val state: String,
    val healthMs: Long? = null, val healthAgeMs: Long? = null,
    val tunnelPort: Int? = null, val connectorId: String? = null, val reconnects: Long? = null,
    val tunnelProtocol: String? = null,
)

internal data class ProcessReading(
    val target: ProcessTarget, val identity: ProcessIdentity?, val time: Long, val elapsed: Long,
    val interval: Long?, val metrics: Map<String, Metric>, val related: List<Map<String, Any?>> = emptyList(),
) {
    fun wire() = mapOf(
        "projectId" to target.owned.project, "projectName" to target.name, "state" to target.state,
        "processGeneration" to target.owned.generation, "processType" to target.owned.role.name,
        "operationId" to target.owned.operationId, "pid" to identity?.child?.pid,
        "launcherPid" to identity?.launcher?.pid, "processGroupId" to identity?.child?.group,
        "processStartTicks" to identity?.child?.startTicks, "scope" to "PRIMARY_PROCESS",
        "timestamp" to Instant.ofEpochMilli(time).toString(), "timestampMs" to time,
        "elapsedRealtimeMs" to elapsed, "samplingIntervalMs" to interval,
        "metrics" to metrics.mapValues { it.value.wire() }, "relatedProcesses" to related,
    )
}

internal fun counterRate(previous: Long?, current: Long?, elapsedMs: Long): Double? =
    if (previous == null || current == null || previous < 0 || current < previous || elapsedMs <= 0) null
    else (current - previous).toDouble() * 1000 / elapsedMs

internal fun cpuPercent(previous: Long?, current: Long?, elapsedMs: Long, ticks: Long, cores: Int): Double? =
    if (ticks <= 0 || cores <= 0) null else counterRate(previous, current, elapsedMs)?.times(100.0 / ticks / cores)

internal class ProcessMetricsCollector(private val cores: Int) {
    private val ticks = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(-1L)
    private data class Previous(
        val identity: ProcessIdentity, val elapsed: Long, val ticks: Long, val mean: Double, val peak: Double,
        val duration: Long, val pss: Metric, val pssAt: Long,
    )
    private val previous = mutableMapOf<String, Previous>()
    private data class Descendants(val identity: ProcessIdentity, val sampled: Long, val children: List<ProcStat>?)
    private val descendants = mutableMapOf<String, Descendants>()
    fun retain(keys: Set<String>) {
        previous.keys.retainAll(keys)
        descendants.keys.retainAll(keys)
    }

    fun sample(target: ProcessTarget, wall: Long, now: Long, expensive: Boolean): ProcessReading? {
        val owned = target.owned
        if (!owned.process.isAlive) return null
        val expected = owned.identity
        val pid = expected?.child?.pid
        val parent = expected?.let { ProcReader.stat(it.launcher.pid) }
        val stat = pid?.let(ProcReader::stat)
        val verified = expected != null && parent != null && stat != null && expected.matches(parent, stat)
        val old = previous[owned.key]?.takeIf { it.identity == expected && verified }
        val elapsed = old?.let { now - it.elapsed }
        val status = if (verified) ProcReader.status(requireNotNull(pid)) else emptyMap()
        val ownedStatus = verified && ProcReader.owned(status)
        val metrics = linkedMapOf<String, Metric>()
        val current = stat?.takeIf { ownedStatus }
        val total = current?.let { it.userTicks + it.systemTicks }
        val cpu = cpuPercent(old?.ticks, total, elapsed ?: 0, ticks, 1)
        val reason = if (current == null) "PROCESS_IDENTITY_UNAVAILABLE" else if (ticks <= 0) "CLOCK_TICKS_UNAVAILABLE" else "VALID_DELTA_REQUIRED"
        metrics["cpuPercent"] = Metric(cpu, "percent_one_core", "PROC_STAT", reason = reason.takeIf { cpu == null })
        metrics["cpuCapacityPercent"] = Metric(cpu?.div(cores), "percent_total_capacity", "PROC_STAT")
        val duration = (old?.duration ?: 0) + if (cpu != null) requireNotNull(elapsed) else 0
        val mean = cpu?.let { (old!!.mean * old.duration + it * elapsed!!) / duration }
        val peak = cpu?.let { maxOf(old!!.peak, it) }
        metrics["cpuAveragePercent"] = Metric(mean, "percent_one_core", "PROC_STAT", if (mean != null) "AGGREGATED" else "UNAVAILABLE")
        metrics["cpuPeakPercent"] = Metric(peak, "percent_one_core", "PROC_STAT", if (peak != null) "AGGREGATED" else "UNAVAILABLE")
        fun time(value: Long?) = Metric(value?.takeIf { ticks > 0 }?.toDouble()?.times(1000.0 / ticks), "ms", "PROC_STAT")
        metrics["userCpuTimeMs"] = time(current?.userTicks)
        metrics["systemCpuTimeMs"] = time(current?.systemTicks)
        metrics["cpuTimeMs"] = time(total)
        metrics["threads"] = Metric(current?.threads, "count", "PROC_STAT")
        for ((name, key) in memoryFields) metrics[name] = Metric(ProcReader.kib(status, key), "bytes", "PROC_STATUS")
        val pssDue = ownedStatus && expensive && (old == null || now - old.pssAt >= 30_000)
        val pss = if (pssDue) {
            val value = ProcReader.kib(ProcReader.fields(requireNotNull(pid), "smaps_rollup"), "Pss")
            Metric(value, "bytes", "PROC_SMAPS_ROLLUP", reason = "PROC_SMAPS_ROLLUP_UNAVAILABLE".takeIf { value == null })
        } else old?.pss ?: Metric(null, "bytes", "PROC_SMAPS_ROLLUP", reason = "SLOW_SAMPLE_PENDING")
        metrics["memoryPssBytes"] = if (!pssDue && pss.value != null) pss.copy(quality = "STALE", reason = "LOW_FREQUENCY_SAMPLE") else pss
        metrics["uptimeMs"] = Metric(now - owned.started, "ms", "SUPERVISOR_ELAPSED_REALTIME")
        metrics["networkReceivedBytes"] = Metric(null, "bytes", "ANDROID_TRAFFIC_STATS", reason = "PER_PROCESS_NETWORK_NOT_AVAILABLE")
        metrics["networkTransmittedBytes"] = metrics.getValue("networkReceivedBytes")
        metrics["healthResponseMs"] = Metric(target.healthMs, "ms", "SUPERVISOR_HEALTH_PROBE",
            if (target.healthMs == null) "UNAVAILABLE" else if ((target.healthAgeMs ?: 0) > 15_000) "STALE" else "MEASURED")
        val discover = expensive || owned.role == ProcessRole.NPM_SCRIPT && owned.telemetry != null
        val knownChildren = descendants[owned.key]?.takeIf { it.identity == expected && ownedStatus }
        val childObservation = if (current != null && expected != null && discover &&
            (knownChildren == null || now - knownChildren.sampled >= 10_000)) {
            Descendants(expected, now, ProcReader.groupChildren(current)).also { descendants[owned.key] = it }
        } else knownChildren
        val children = childObservation?.children?.filter { child ->
            ProcReader.stat(child.pid)?.let {
                it.startTicks == child.startTicks && it.parent == child.parent && it.group == child.group && it.state != "Z"
            } == true
        }
        val related = if (ownedStatus) buildList {
            if (parent != null) add(mapOf("pid" to parent.pid, "processType" to ProcessRole.NATIVE_LAUNCHER.name))
            children.orEmpty().forEach {
                add(mapOf("pid" to it.pid, "processType" to "SUPPORTED_CHILD_PROCESS", "parentPid" to it.parent,
                    "processGroupId" to it.group, "startTicks" to it.startTicks))
            }
        } else emptyList()
        metrics["observedGroupChildren"] = Metric(children?.size, "count", "PROC_TASK_CHILDREN",
            if (children != null) "ESTIMATED" else "UNAVAILABLE",
            if (children != null) "BOUNDED_GROUP_DISCOVERY" else "CHILD_DISCOVERY_UNAVAILABLE")
        if (owned.role in setOf(ProcessRole.NODE_SERVER, ProcessRole.NPM_SCRIPT)) {
            val telemetryPids = if (owned.role == ProcessRole.NPM_SCRIPT) children.orEmpty().map { it.pid }.toSet()
                else setOfNotNull(pid.takeIf { ownedStatus })
            metrics.putAll(NodeTelemetry.read(owned, telemetryPids, wall))
        }
        if (!owned.process.isAlive) return null
        if (ownedStatus) {
            val after = ProcReader.stat(requireNotNull(pid))
            val parentAfter = ProcReader.stat(requireNotNull(parent).pid)
            if (after == null || parentAfter == null || !requireNotNull(expected).matches(parentAfter, after)) return null
            previous[owned.key] = Previous(expected, now, requireNotNull(total), mean ?: 0.0, peak ?: 0.0,
                duration, pss, if (pssDue) now else old?.pssAt ?: 0)
        } else previous.remove(owned.key)
        return ProcessReading(target, expected.takeIf { ownedStatus }, wall, now, elapsed, metrics, related)
    }

    companion object {
        private val memoryFields = mapOf("memoryRssBytes" to "VmRSS", "memoryVirtualBytes" to "VmSize",
            "memorySwapBytes" to "VmSwap", "memoryPeakRssBytes" to "VmHWM")
    }
}
