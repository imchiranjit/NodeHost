package com.nodehost.packages

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal class RegistryQuery {
    private val cancelled = AtomicBoolean()

    @Volatile private var connection: HttpsURLConnection? = null

    fun attach(value: HttpsURLConnection) {
        connection = value
        check()
    }

    fun cancel() {
        cancelled.set(true)
        connection?.let { current -> disconnects.execute { runCatching { current.disconnect() } } }
    }

    fun detach() {
        connection = null
    }

    fun check() {
        if (cancelled.get()) packageError("PACKAGE_OPERATION_CANCELLED", "The registry request was superseded.")
    }

    private companion object {
        val disconnects = Executors.newSingleThreadExecutor()
    }
}

internal class PackageRegistryClient {
    private data class Cached(val body: JSONObject, val expires: Long)
    private val cache = LinkedHashMap<String, Cached>(12, 0.75f, true)
    fun search(route: RegistryRoute, text: String, offset: Int, request: RegistryQuery): Map<String, Any?> {
        val result = get(route, "-/v1/search?text=${encode(text)}&from=$offset&size=25", request,
            // Registry-wide search should never use a scoped credential.
            authenticate = route.scope.isEmpty())
        val objects = result.optJSONArray("objects")
            ?: packageError("REGISTRY_UNREACHABLE", "This registry does not expose npm search results.")
        val items = (0 until minOf(objects.length(), 25)).mapNotNull { index ->
            val row = objects.optJSONObject(index) ?: return@mapNotNull null
            val pkg = row.optJSONObject("package") ?: return@mapNotNull null
            val name = runCatching { PackageSpec.name(pkg.optString("name")) }.getOrNull() ?: return@mapNotNull null
            mapOf("name" to name, "version" to pkg.text("version", 128), "description" to pkg.text("description", 600),
                "publisher" to pkg.optJSONObject("publisher")?.text("username", 100),
                "keywords" to pkg.optJSONArray("keywords").strings(12),
                "weeklyDownloads" to row.optJSONObject("downloads")?.optLong("weekly")?.takeIf { it > 0 },
                "score" to row.optJSONObject("score")?.optDouble("final")?.takeIf { it.isFinite() })
        }
        return mapOf("items" to items, "nextOffset" to (offset + objects.length()).takeIf {
            objects.length() == 25 && it < result.optInt("total", it + 1) && it < 2500
        })
    }

    fun packument(route: RegistryRoute, name: String): JSONObject =
        get(route, name.replace("/", "%2F"), RegistryQuery(), maxBytes = 10 * 1024 * 1024,
            accept = "application/vnd.npm.install-v1+json")

    fun version(route: RegistryRoute, name: String, version: String): JSONObject =
        get(route, name.replace("/", "%2F") + "/" + encode(version), RegistryQuery())

    fun readme(route: RegistryRoute, name: String): String? = runCatching {
        get(route, name.replace("/", "%2F"), RegistryQuery(), maxBytes = 2 * 1024 * 1024).text("readme", 50000)
    }.getOrNull()

    fun ping(route: RegistryRoute): Map<String, Any?> {
        get(route, "-/ping", RegistryQuery(), authenticate = route.scope.isEmpty())
        return mapOf("reachable" to true, "url" to route.endpoint.url)
    }

    private fun get(
        route: RegistryRoute, suffix: String, request: RegistryQuery,
        authenticate: Boolean = true, maxBytes: Int = 2 * 1024 * 1024, accept: String = "application/json",
    ): JSONObject {
        request.check()
        val url = route.endpoint.uri.resolve(suffix).toURL()
        val cacheKey = if (accept != "application/json" && route.credential == null) "${url}:$accept" else null
        if (cacheKey != null) synchronized(cache) {
            cache[cacheKey]?.takeIf { it.expires > android.os.SystemClock.elapsedRealtime() }?.let { return it.body }
        }
        val connection = url.openConnection() as HttpsURLConnection
        try {
            request.attach(connection)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("User-Agent", "NodeHost npm package manager")
            if (authenticate) route.token()?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            when (connection.responseCode) {
                200 -> Unit
                401 -> packageError("REGISTRY_AUTH_REQUIRED", "This registry requires a valid project token.")
                403 -> packageError("REGISTRY_AUTH_FAILED", "The registry denied this request.")
                404 -> packageError("PACKAGE_NOT_FOUND", "The package or registry endpoint was not found.")
                else -> packageError("REGISTRY_UNREACHABLE", "The registry returned HTTP ${connection.responseCode}. Check the configured URL.")
            }
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    request.check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > maxBytes)
                        packageError("PACKAGE_RESPONSE_TOO_LARGE", "The registry response exceeded the supported size.")
                    output.write(buffer, 0, count)
                }
            }
            val body = JSONObject(output.toString(Charsets.UTF_8.name()))
            if (cacheKey != null && output.size() <= 512 * 1024) synchronized(cache) {
                cache[cacheKey] = Cached(body, android.os.SystemClock.elapsedRealtime() + 120000)
                while (cache.size > 8) cache.remove(cache.keys.first())
            }
            return body
        } catch (error: PackageFailure) {
            throw error
        } catch (_: Exception) {
            request.check()
            packageError("REGISTRY_UNREACHABLE", "Could not read a valid HTTPS registry response. Check the network and try again.")
        } finally {
            request.detach()
            connection.disconnect()
        }
    }

    companion object {
        private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}

internal fun JSONObject.text(key: String, max: Int = 256): String? =
    (opt(key) as? String)?.take(max)?.takeIf(String::isNotEmpty)

internal fun JSONArray?.strings(maximum: Int): List<String> =
    (0 until minOf(this?.length() ?: 0, maximum)).mapNotNull { (this?.opt(it) as? String)?.take(256) }

internal fun JSONObject?.stringFields(limit: Int): Map<String, String> =
    this?.keys()?.asSequence()?.take(limit)?.mapNotNull { key -> text(key)?.let { key.take(214) to it } }?.toMap().orEmpty()
