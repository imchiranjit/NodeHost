package com.nodehost

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.Properties
import javax.net.ssl.HttpsURLConnection

class TunnelRuntime(private val context: Context, private val launcher: File) {
    private val connector = File(context.applicationInfo.nativeLibraryDir, "libcloudflared_exec.so")
    private val metadata by lazy {
        Properties().apply {
            runCatching { context.assets.open("runtime/cloudflared/build.properties").use { load(it) } }
        }
    }
    fun available() = connector.canExecute() && launcher.canExecute() && metadata.containsKey("cloudflared")

    fun info() = mapOf(
        "available" to available(), "version" to metadata.getProperty("cloudflared"),
        "sha256" to metadata.getProperty("sha256"), "source" to metadata.getProperty("source"),
        "abi" to android.os.Build.SUPPORTED_ABIS.first(),
    )

    fun start(port: Int, config: TunnelConfig, home: File, token: ByteArray?): Process {
        check(available()) { "Cloudflare runtime is missing from this APK." }
        check(home.isDirectory || home.mkdirs()) { "Cannot create connector working directory." }
        val args = mutableListOf(
            launcher.absolutePath, connector.absolutePath, "tunnel", "--no-autoupdate",
            "--metrics", "127.0.0.1:0", "--protocol", "auto", "--grace-period", "2s",
            "--retries", "3", "--loglevel", "info", "--output", "json",
            "--management-diagnostics=false",
        )
        if (config.mode == "named") args += listOf("run", "--token-file", "-")
        else args += listOf("--url", "http://127.0.0.1:$port")
        val builder = ProcessBuilder(args).directory(home).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            putAll(mapOf("PATH" to "/system/bin", "HOME" to home.absolutePath,
                "TMPDIR" to home.absolutePath, "NO_AUTOUPDATE" to "true", "NODEHOST_REPORT_LAUNCHER_PID" to "1"))
        }
        val process = builder.start()
        try {
            process.outputStream.use { input -> if (token != null) input.write(token) }
        } catch (e: Exception) {
            process.destroy()
            throw IllegalStateException("Could not initialize connector input.", e)
        }
        return process
    }

    fun connected(metricsPort: Int, connectorId: String): Boolean {
        val conn = URL("http://127.0.0.1:$metricsPort/ready").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            conn.connectTimeout = 400
            conn.readTimeout = 400
            conn.instanceFollowRedirects = false
            if (conn.responseCode != 200) return false
            val buffer = ByteArray(1024)
            val length = conn.inputStream.use { stream ->
                var used = 0
                while (used < buffer.size) {
                    val count = stream.read(buffer, used, buffer.size - used)
                    if (count < 0) break
                    used += count
                }
                used
            }
            val body = JSONObject(String(buffer, 0, length, Charsets.UTF_8))
            body.optString("connectorId") == connectorId && body.optInt("readyConnections") > 0
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    fun verifyPublic(url: String): Boolean {
        val conn = URL(url).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        return try {
            conn.connectTimeout = 3500
            conn.readTimeout = 3500
            conn.instanceFollowRedirects = false
            conn.requestMethod = "HEAD"
            conn.useCaches = false
            conn.responseCode in 200..299 && conn.getHeaderField("CF-Ray") != null
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }
}
