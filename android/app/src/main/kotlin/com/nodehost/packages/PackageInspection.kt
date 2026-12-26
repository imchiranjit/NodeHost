package com.nodehost.packages

import org.json.JSONObject
import java.net.URI

internal object PackageInspection {
    private const val NODE_LIMIT = 3000

    fun installed(manifest: PackageManifest, npm: JSONObject): Map<String, Any?> {
        val children = npm.optJSONObject("dependencies") ?: JSONObject()
        val rows = manifest.declared.map { entry ->
            val node = children.optJSONObject(entry.name)
            val installed = manifest.installedVersion(entry.name)
            mapOf("name" to entry.name, "category" to entry.type.name, "requested" to entry.range,
                "installed" to installed, "locked" to manifest.lockedVersion(entry.name),
                "status" to status(node, installed), "deprecated" to node?.text("deprecated", 400), "direct" to true)
        }
        val directNames = manifest.declared.mapTo(hashSetOf()) { it.name }
        val transitive = (tree(npm)["nodes"] as List<*>).filterIsInstance<Map<*, *>>()
            .filter { it["parent"] != null || it["name"] !in directNames }
            .distinctBy { it["name"] to it["version"] }
            .map { node ->
                mapOf("name" to node["name"], "category" to "TRANSITIVE", "installed" to node["version"],
                    "status" to node["status"], "direct" to false)
            }
        return mapOf("items" to rows + transitive, "workspaces" to manifest.workspace,
            "nodeModulesPresent" to java.io.File(manifest.root, "node_modules").isDirectory,
            "directCount" to directNames.size, "installedCount" to rows.filter { it["installed"] != null }.distinctBy { it["name"] }.size,
            "missingCount" to rows.filter { it["status"] == "MISSING" }.distinctBy { it["name"] }.size,
            "problems" to npm.optJSONArray("problems").strings(50).map { NpmCommandExecutor.redact(it, emptyList()) })
    }

    fun tree(npm: JSONObject): Map<String, Any?> {
        data class Pending(val name: String, val node: JSONObject, val parent: Int?, val depth: Int, val ancestors: Set<String>)
        val pending = ArrayDeque<Pending>()
        val rows = ArrayList<Map<String, Any?>>()
        fun add(children: JSONObject?, parent: Int?, depth: Int, ancestors: Set<String>) {
            children?.keys()?.asSequence()?.take((NODE_LIMIT - rows.size - pending.size).coerceAtLeast(0))?.forEach { name ->
                children.optJSONObject(name)?.let { pending.addLast(Pending(name.take(214), it, parent, depth, ancestors)) }
            }
        }
        var truncated = false
        add(npm.optJSONObject("dependencies"), null, 0, emptySet())
        while (pending.isNotEmpty()) {
            val (name, node, parent, depth, ancestors) = pending.removeFirst()
            val version = node.text("version", 128)
            val key = "$name@${version.orEmpty()}"
            val child = node.optJSONObject("dependencies")
            val repeats = key in ancestors
            val warnings = node.optJSONArray("problems").strings(8).map { NpmCommandExecutor.redact(it, emptyList()) }
            val index = rows.size
            rows += mapOf("id" to index, "parent" to parent, "depth" to depth, "name" to name,
                "version" to version, "status" to status(node, version), "deduplicated" to node.optBoolean("deduped"),
                "cycle" to repeats, "warnings" to warnings)
            if (child != null && child.length() > 0) {
                if (depth >= 40 || child.length() > NODE_LIMIT - rows.size - pending.size) truncated = true
                if (!repeats && depth < 40) add(child, index, depth + 1, ancestors + key)
            }
        }
        return mapOf("nodes" to rows, "truncated" to (truncated || rows.size >= NODE_LIMIT),
            "problems" to npm.optJSONArray("problems").strings(50).map { NpmCommandExecutor.redact(it, emptyList()) })
    }

    private fun status(node: JSONObject?, installed: String?): String = when {
        node?.optBoolean("extraneous") == true -> "EXTRANEOUS"
        node?.has("invalid") == true && node.opt("invalid") != false -> "INVALID"
        installed == null || node?.optBoolean("missing") == true -> "MISSING"
        else -> "INSTALLED"
    }

    fun audit(result: NpmResult): Map<String, Any?> {
        val json = result.json()
        val available = json?.optJSONObject("vulnerabilities")
        val counts = json?.optJSONObject("metadata")?.optJSONObject("vulnerabilities")
        val checked = System.currentTimeMillis()
        if (result.exit !in 0..1 || json == null || json.has("error") || available == null || counts == null)
            return mapOf("status" to "UNAVAILABLE", "checkedAt" to checked,
                "message" to "The selected registry did not return a supported audit report.")
        val findings = available.keys().asSequence().take(300).mapNotNull { name ->
            val item = available.optJSONObject(name) ?: return@mapNotNull null
            val fix = item.optJSONObject("fixAvailable")
            val via = item.optJSONArray("via")
            mapOf("name" to name.take(214), "severity" to severity(item.optString("severity")),
                "range" to item.text("range"), "direct" to item.optBoolean("isDirect"),
                "nodes" to item.optJSONArray("nodes").strings(20),
                "advisories" to (0 until minOf(via?.length() ?: 0, 15)).mapNotNull { index ->
                    when (val advisory = via?.opt(index)) {
                        is JSONObject -> mapOf("title" to advisory.text("title", 500), "range" to advisory.text("range"),
                            "url" to safeLink(advisory.text("url", 1024)), "severity" to severity(advisory.optString("severity")))
                        is String -> mapOf("title" to advisory.take(214))
                        else -> null
                    }
                },
                "remediation" to if (fix != null) mapOf("name" to fix.text("name"), "version" to fix.text("version"),
                    "major" to fix.optBoolean("isSemVerMajor")) else item.optBoolean("fixAvailable"))
        }.toList()
        return mapOf("status" to if (counts.optInt("total") == 0 && available.length() == 0) "CLEAR" else "VULNERABLE",
            "checkedAt" to checked, "counts" to listOf("info", "low", "moderate", "high", "critical").associateWith { counts.optInt(it) },
            "findings" to findings, "truncated" to (available.length() > findings.size))
    }

    private fun severity(raw: String) = raw.uppercase().takeIf { it in setOf("INFO", "LOW", "MODERATE", "HIGH", "CRITICAL") } ?: "UNKNOWN"

    fun safeLink(raw: String?): String? = raw?.removePrefix("git+")?.let { value ->
        runCatching {
            val url = URI(value)
            value.takeIf { url.scheme.equals("https", true) && url.host != null && url.userInfo == null }
        }.getOrNull()
    }
}
