package com.nodehost.monitoring

import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

internal object NodeTelemetry {
    fun read(target: MonitoredProcess, pids: Set<Int>, wall: Long): Map<String, Metric> {
        val file = target.telemetry ?: return emptyMap()
        val values = if (pids.isNotEmpty()) runCatching {
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
            try {
                FileInputStream(fd).use { input ->
                    val stat = Os.fstat(fd)
                    require(OsConstants.S_ISREG(stat.st_mode) && stat.st_size in 1..2048)
                    require(wall / 1000 - stat.st_mtime in 0..15)
                    val data = ByteArray(2049)
                    val count = input.read(data)
                    require(count in 1..2048 && input.read() == -1)
                    val text = String(data, 0, count, Charsets.UTF_8)
                    val pid = JSONObject(text).opt("pid") as? Int
                    require(pid != null && pid in pids)
                    parse(text, target.generation, pid)
                }
            } finally {
                if (fd.valid()) Os.close(fd)
            }
        }.getOrNull() else null
        return fields.mapValues { (name, unit) ->
            val value = values?.get(name)
            Metric(value, unit, "NODE_PRELOAD", if (value != null) "SELF_REPORTED" else "UNAVAILABLE",
                "TELEMETRY_PENDING_OR_STALE".takeIf { value == null })
        }
    }

    fun parse(text: String, generation: Long, pid: Int): Map<String, Double> {
        require(text.length <= 2048)
        val row = JSONObject(text)
        require(row.opt("generation") == generation.toString() && row.opt("pid") == pid)
        return fields.keys.mapNotNull { name ->
            val value = (row.opt(name.removePrefix("node").replaceFirstChar { it.lowercaseChar() }) as? Number)?.toDouble()
            val limit = if (name == "nodeEventLoopUtilization") 1.0 else 9_007_199_254_740_991.0
            value?.takeIf { it in 0.0..limit }?.let { name to it }
        }.toMap()
    }

    private val fields = mapOf(
        "nodeRss" to "bytes", "nodeHeapTotal" to "bytes", "nodeHeapUsed" to "bytes", "nodeExternal" to "bytes",
        "nodeArrayBuffers" to "bytes", "nodeEventLoopUtilization" to "ratio", "nodeEventLoopP99Ms" to "ms",
        "nodeActiveResources" to "count", "nodeUptimeSeconds" to "seconds",
    )
}
