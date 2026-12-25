package com.nodehost

import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.TimeUnit

enum class HealthType { PROCESS_ONLY, TCP, HTTP }

data class HealthConfig(
    val enabled: Boolean,
    val type: HealthType,
    val path: String,
    val intervalMs: Long,
    val timeoutMs: Int,
    val graceMs: Long,
    val failureThreshold: Int,
    val successThreshold: Int,
    val codes: Set<Int>,
    val restartOnFailure: Boolean,
) {
    companion object {
        fun read(json: JSONObject?): HealthConfig {
            val cfg = json ?: JSONObject()
            val expected = cfg.optJSONArray("expectedStatusCodes")
            return HealthConfig(
                cfg.optBoolean("enabled"), HealthType.valueOf(cfg.optString("type", "TCP")),
                cfg.optString("path", "/health"), cfg.optInt("intervalSeconds", 30) * 1000L,
                cfg.optInt("timeoutSeconds", 5) * 1000,
                cfg.optInt("startupGraceSeconds", 20) * 1000L,
                cfg.optInt("failureThreshold", 3), cfg.optInt("successThreshold", 1),
                expected?.let { (0 until it.length()).map(it::getInt).toSet() } ?: setOf(200, 204),
                cfg.optBoolean("restartOnFailure"),
            ).also {
                require(it.intervalMs in 1000..3600000 && cfg.optInt("timeoutSeconds", 5) in 1..30 &&
                    it.graceMs in 0..120000 && it.failureThreshold in 1..20 && it.successThreshold in 1..20 &&
                    it.codes.isNotEmpty() && it.codes.all { code -> code in 100..599 }) { "INVALID_CONFIG: Invalid health settings" }
                require(it.path.length <= 2048 && it.path.startsWith("/") && !it.path.startsWith("//") &&
                    it.path.all { c -> c.code in 33..126 } && URI(it.path).rawFragment == null) {
                    "INVALID_CONFIG: Enter a local HTTP path, such as /health"
                }
            }
        }
    }
}

class HealthMonitor {
    data class Result(val elapsedMs: Long, val error: String?)

    fun probe(config: HealthConfig, port: Int, startupOnly: Boolean): Result {
        val started = System.nanoTime()
        val type = if (startupOnly) HealthType.TCP else config.type
        val timeout = if (startupOnly) 250 else config.timeoutMs
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
        val error = try {
            if (type == HealthType.PROCESS_ONLY) null else Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), timeout)
                if (type == HealthType.TCP) null else {
                    socket.getOutputStream().write("GET ${config.path} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray())
                    val input = socket.getInputStream().buffered()
                    val line = StringBuilder()
                    while (line.length < 256) {
                        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (remaining < 1) throw java.net.SocketTimeoutException()
                        socket.soTimeout = remaining.toInt()
                        val byte = input.read()
                        if (byte == -1 || byte == 10) break
                        line.append(byte.toChar())
                    }
                    val code = statusLine.matchEntire(line.toString().trimEnd('\r'))?.groupValues?.get(1)?.toInt()
                    when {
                        code == null -> "Invalid HTTP status line"
                        code !in config.codes -> "Unexpected HTTP status $code"
                        else -> null
                    }
                }
            }
        } catch (e: java.net.SocketTimeoutException) {
            "Local probe timed out"
        } catch (e: java.io.IOException) {
            "Local endpoint did not respond"
        }
        return Result(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error)
    }

    private companion object {
        val statusLine = Regex("""HTTP/1\.[01] (\d{3})(?: .*)?""")
    }
}
