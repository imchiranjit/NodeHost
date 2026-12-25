package com.nodehost

import java.net.URI
import java.util.Locale

data class TunnelConfig(
    val enabled: Boolean = false,
    val mode: String = "quick",
    val hostname: String? = null,
    val accessProtected: Boolean = false,
) {
    fun toMap(hasToken: Boolean) = mapOf(
        "enabled" to enabled, "mode" to mode, "hostname" to hostname,
        "accessProtected" to accessProtected, "hasToken" to hasToken,
    )

    companion object {
        private const val LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
        private val quickHost = Regex("$LABEL\\.trycloudflare\\.com")
        private val customHost = Regex("(?:$LABEL\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])")
        private val quickLine = Regex("""\|\s+(https://[^\s|]+)\s+\|""")

        fun quickUrl(message: String): String? {
            val url = quickLine.matchEntire(message)?.groupValues?.get(1) ?: return null
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            return url.takeIf { url == "https://$host" && quickHost.matches(host) }
        }

        fun hostname(value: String?): String {
            val host = value.orEmpty().trim().lowercase(Locale.ROOT)
            require(host.length <= 253 && customHost.matches(host) &&
                !host.endsWith(".localhost") && !host.endsWith(".local") &&
                !host.endsWith(".trycloudflare.com") && host != "trycloudflare.com") {
                "Enter the public hostname configured in the Cloudflare dashboard."
            }
            return host
        }
    }
}
