package com.nodehost.monitoring

import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

internal object TunnelMetrics {
    private data class Field(val metric: String, val unit: String, val sumLabels: Boolean = false)
    private val supported = mapOf(
        "cloudflared_tunnel_ha_connections" to Field("tunnelConnections", "count"),
        "cloudflared_tunnel_total_requests" to Field("tunnelRequests", "count"),
        "cloudflared_tunnel_request_errors" to Field("tunnelRequestErrors", "count"),
        "cloudflared_tunnel_concurrent_requests_per_tunnel" to Field("tunnelInFlight", "count", true),
    )

    fun scrape(target: ProcessTarget): Map<String, Metric> {
        val port = target.tunnelPort
        val id = target.connectorId
        val data = if (port != null && id != null && target.owned.process.isAlive) runCatching {
            val ready = org.json.JSONObject(fetch(port, "ready", 2048, allowUnavailable = true))
            require(ready.optString("connectorId") == id)
            parse(fetch(port, "metrics", 96 * 1024))
        }.getOrDefault(emptyMap()) else emptyMap()
        return supported.values.associate { field ->
            val value = data[field.metric]
            field.metric to Metric(value, field.unit, "CLOUDFLARED_PROMETHEUS",
                if (value != null && field.sumLabels) "AGGREGATED" else if (value != null) "MEASURED" else "UNAVAILABLE")
        } + mapOf(
            "tunnelReconnectEpisodes" to Metric(target.reconnects, "count", "TUNNEL_SUPERVISOR"),
            "tunnelBandwidth" to Metric(null, "bytes_per_second", "CLOUDFLARED_PROMETHEUS", reason = "RELIABLE_BANDWIDTH_COUNTER_UNAVAILABLE"),
        )
    }

    fun parse(body: String): Map<String, Double> {
        require(body.length <= 96 * 1024)
        val metrics = mutableMapOf<String, Double>()
        val seen = hashSetOf<String>()
        for (line in body.lineSequence()) {
            if (line.isEmpty() || line.startsWith('#')) continue
            val name = line.takeWhile { it != '{' && !it.isWhitespace() }
            val field = supported[name] ?: continue
            val end = if (line.getOrNull(name.length) == '{') line.lastIndexOf('}') + 1 else name.length
            if (end < name.length || !seen.add(line.take(end))) continue
            val value = line.drop(end).trim().substringBefore(' ').toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0 } ?: continue
            if (field.sumLabels) metrics.merge(field.metric, value, Double::plus) else metrics[field.metric] = value
        }
        return metrics.filterValues { it.isFinite() }
    }

    private fun fetch(port: Int, path: String, limit: Int, allowUnavailable: Boolean = false): String {
        require(port in 1..65535)
        val request = URL("http://127.0.0.1:$port/$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            request.connectTimeout = 250
            request.readTimeout = 250
            request.instanceFollowRedirects = false
            val start = SystemClock.elapsedRealtime()
            val code = request.responseCode
            require(code == 200 || allowUnavailable && code == 503)
            (if (code == 200) request.inputStream else request.errorStream).use { input ->
                val buffer = ByteArray(limit + 1)
                var size = 0
                while (size < buffer.size) {
                    require(SystemClock.elapsedRealtime() - start < 500)
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    size += count
                }
                require(size <= limit)
                String(buffer, 0, size, Charsets.UTF_8)
            }
        } finally {
            request.disconnect()
        }
    }
}
