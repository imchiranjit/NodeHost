package com.nodehost.git

import com.nodehost.EventStream
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal class GitHub(private val credentials: GitCredentials, private val events: EventStream) {
    @Volatile private var retryAfter = 0L

    fun execute(method: String, args: Map<*, *>): Any? {
        when (method) {
            "account.connect" -> {
                val token = credentials.token(args["token"])
                val identity = identity(request("/user", token).body as JSONObject)
                credentials.connect(identity.getValue("login") as String, token)
                events.emit("github.accountChanged")
                return identity + ("connected" to true)
            }
            "account.disconnect" -> {
                args.confirm()
                credentials.disconnect()
                events.emit("github.accountChanged")
                return null
            }
            "account.status" -> {
                val row = credentials.account()
                return if (row == null) mapOf("connected" to false) else if (args["refresh"] == true) {
                    val identity = identity(request("/user", credentials.read(row)).body as JSONObject)
                    identity + ("connected" to true)
                } else mapOf("connected" to true, "login" to row.username)
            }
        }
        val row = credentials.account()
        val token = row?.let(credentials::read)
        val page = args.number("page", 1, 1..100)
        val count = 30
        val pagination = "per_page=$count&page=$page"
        return when (method) {
            "repositories.list" -> {
                if (token == null) gitError("GITHUB_AUTH_REQUIRED", "Connect GitHub to browse repositories you can access.")
                val visibility = (args["visibility"] as? String)?.takeIf { it in setOf("public", "private") } ?: "all"
                val response = request("/user/repos?visibility=$visibility&sort=updated&$pagination", token)
                page(response, page) { repository(it) }
            }
            "repositories.search" -> {
                val query = args.string("query", 160).trim()
                if (query.isEmpty()) gitError("GIT_ARGUMENT_INVALID", "Enter a repository search term.")
                val filter = when (args["visibility"]) { "private" -> " is:private"; "public" -> " is:public"; else -> "" }
                val response = request("/search/repositories?q=${encode(query + filter)}&$pagination", token)
                val data = response.body as JSONObject
                page(response.copy(body = data.getJSONArray("items")), page) { repository(it) }
            }
            "repositories.branches", "repositories.tags" -> {
                val owner = segment(args["owner"])
                val name = segment(args["repository"])
                val endpoint = method.substringAfter('.')
                val response = request("/repos/$owner/$name/$endpoint?$pagination", token)
                page(response, page) {
                    mapOf("name" to it.getString("name"), "hash" to it.getJSONObject("commit").getString("sha"),
                        "protected" to it.optBoolean("protected"))
                }
            }
            "repositories.create" -> {
                args.confirm()
                if (token == null) gitError("GITHUB_AUTH_REQUIRED", "Connect GitHub before creating a repository.")
                val owner = segment(args["owner"])
                val private = args["private"] != false
                val name = segment(args["name"])
                if (!private && args["confirmPublic"] != true)
                    gitError("GIT_PERMISSION_DENIED", "Confirm creation of a public repository.")
                val endpoint = if (owner.equals(row.username, true)) "/user/repos" else "/orgs/$owner/repos"
                val body = JSONObject().put("name", name).put("private", private).put("auto_init", false)
                    .put("description", if (args["description"] == null) "" else args.string("description", 350))
                repository(request(endpoint, token, body).body as JSONObject)
            }
            else -> gitError("GIT_OPERATION_UNSUPPORTED", "This GitHub operation is unavailable.")
        }
    }

    private fun identity(json: JSONObject) = mapOf("login" to json.getString("login"), "name" to json.optString("name"))

    private fun repository(json: JSONObject): Map<String, Any?> {
        val owner = segment(json.getJSONObject("owner").getString("login"))
        val name = segment(json.getString("name"))
        return mapOf("owner" to owner, "name" to name, "fullName" to "$owner/$name",
            "description" to json.optString("description").take(600), "private" to json.getBoolean("private"),
            "archived" to json.optBoolean("archived"), "fork" to json.optBoolean("fork"),
            "defaultBranch" to json.optString("default_branch"), "url" to GitPolicy.url("https://github.com/$owner/$name.git"))
    }

    private fun segment(input: Any?): String = (input as? String)?.takeIf {
        Regex("[A-Za-z0-9_.-]{1,100}").matches(it) && it != "." && it != ".."
    } ?: gitError("GIT_ARGUMENT_INVALID", "Enter a valid GitHub owner or repository name.")

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private data class Response(val body: Any, val next: Boolean)

    private fun page(response: Response, page: Int, read: (JSONObject) -> Map<String, Any?>): Any {
        val array = response.body as JSONArray
        return mapOf("items" to (0 until array.length()).map { read(array.getJSONObject(it)) },
            "nextPage" to (page + 1).takeIf { page < 100 && response.next })
    }

    private fun request(path: String, token: String?, body: JSONObject? = null): Response {
        if (System.currentTimeMillis() < retryAfter) gitError("GITHUB_RATE_LIMITED", "GitHub rate limit reached. Try again later.")
        val connection = URL("https://api.github.com$path").openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2026-03-10")
            connection.setRequestProperty("User-Agent", "NodeHost-Android")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            when (val status = connection.responseCode) {
                in 200..299 -> Unit
                401 -> gitError("GITHUB_AUTH_REQUIRED", "GitHub rejected the token. Replace or disconnect it.")
                403, 429 -> {
                    val delay = connection.getHeaderField("Retry-After")?.toLongOrNull()
                    val reset = connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                    if (status == 429 || delay != null || connection.getHeaderField("X-RateLimit-Remaining") == "0") {
                        val now = System.currentTimeMillis()
                        retryAfter = if (delay != null) now + delay.coerceIn(1, 7200) * 1000
                            else if (reset != null) (reset * 1000).coerceIn(now + 60_000, now + 7_200_000)
                            else now + 60_000
                        gitError("GITHUB_RATE_LIMITED", "GitHub rate limit reached. Try again later.")
                    }
                    gitError("GITHUB_PERMISSION_DENIED", "GitHub denied access. Check token permissions and organization approval.")
                }
                404 -> gitError("GITHUB_REPOSITORY_NOT_FOUND", "GitHub could not access the selected repository.")
                422 -> gitError("GITHUB_REQUEST_REJECTED", "Review the repository name and ownership.")
                else -> gitError("GITHUB_REQUEST_FAILED", "GitHub returned HTTP $status.")
            }
            val content = connection.inputStream.use { it.readGitBytes(2 * 1024 * 1024 + 1) }
            if (content.size > 2 * 1024 * 1024) gitError("GIT_OUTPUT_LIMIT", "GitHub response exceeded the page size limit.")
            val value = JSONTokener(content.gitText()).nextValue()
            return Response(value, connection.getHeaderField("Link").orEmpty().contains("rel=\"next\""))
        } catch (failure: GitFailure) {
            throw failure
        } catch (_: javax.net.ssl.SSLException) {
            gitError("GIT_TLS_ERROR", "GitHub HTTPS could not be verified.")
        } catch (_: Exception) {
            gitError("GITHUB_REQUEST_FAILED", "GitHub could not be reached or returned an invalid response.")
        } finally {
            connection.disconnect()
        }
    }
}
