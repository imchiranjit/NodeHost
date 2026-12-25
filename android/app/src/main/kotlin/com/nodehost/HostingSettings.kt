package com.nodehost

import android.content.Context

data class HostingLimits(
    val servers: Int, val installs: Int, val tunnels: Int, val startupMs: Long, val shutdownMs: Long,
    val logFiles: Int, val logBytes: Int, val historyDays: Int, val wakeLock: Boolean, val boot: Boolean,
) {
    fun snapshot() = mapOf(
        "maxServers" to servers, "maxInstallJobs" to installs, "maxTunnels" to tunnels,
        "startupTimeoutMs" to startupMs, "shutdownTimeoutMs" to shutdownMs,
        "logFiles" to logFiles, "logBytes" to logBytes, "historyDays" to historyDays,
        "wakeLock" to wakeLock, "bootRestoration" to boot,
    )
}

class HostingSettings(context: Context) {
    private val preferences = context.getSharedPreferences("hosting", Context.MODE_PRIVATE)

    fun read() = HostingLimits(
        preferences.getInt("maxServers", 3), preferences.getInt("maxInstallJobs", 1),
        preferences.getInt("maxTunnels", 3), preferences.getInt("startupTimeoutMs", 20000).toLong(),
        preferences.getInt("shutdownTimeoutMs", 5000).toLong(), preferences.getInt("logFiles", 2),
        preferences.getInt("logBytes", 2 * 1024 * 1024), preferences.getInt("historyDays", 30),
        preferences.getBoolean("wakeLock", false), preferences.getBoolean("bootRestoration", false),
    )

    fun update(values: Map<*, *>): Map<String, Any> {
        val edit = preferences.edit()
        for ((key, range) in ranges) {
            if (key !in values) continue
            val value = (values[key] as? Number)?.toString()?.toIntOrNull()
            require(value != null && value in range) { "INVALID_CONFIG: $key must be in $range" }
            edit.putInt(key, value)
        }
        for (key in listOf("wakeLock", "bootRestoration")) {
            if (key !in values) continue
            val value = values[key] as? Boolean ?: throw IllegalArgumentException("INVALID_CONFIG: $key must be true or false")
            edit.putBoolean(key, value)
        }
        check(edit.commit()) { "STORAGE_ERROR: Could not save settings" }
        return read().snapshot()
    }

    private companion object {
        val ranges = mapOf(
            "maxServers" to 1..12, "maxInstallJobs" to 1..4, "maxTunnels" to 1..8,
            "startupTimeoutMs" to 100..120000, "shutdownTimeoutMs" to 100..120000,
            "logFiles" to 1..10, "logBytes" to 65536..4194304, "historyDays" to 1..365,
        )
    }
}
