package com.nodehost

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.UUID

class ProjectRepository(
    private val context: Context, base: File, private val store: Store, private val environment: EnvironmentManager,
) {
    private val db = store.projects()
    private val projects = File(base, "projects").apply { mkdirs() }
    private val importer = Importer(context, base)

    fun folder(id: String): File {
        require(UUID.fromString(id).toString() == id) { "Invalid project ID" }
        return File(projects, id)
    }
    fun config(id: String) = JSONObject(requireNotNull(db.get(id)) { "PROJECT_NOT_FOUND: Project not found" }.configuration)
    fun source(id: String) = File(folder(id), "source")
    private fun validate(data: Map<*, *>, root: File): JSONObject {
        val name = data["name"]?.toString()?.trim().orEmpty()
        require(name.isNotBlank() && name.length <= 100) { "Invalid project name" }
        val port = data["port"].toString().toIntOrNull() ?: 0
        require(port in 1024..65535) { "Port must be between 1024 and 65535" }
        val host = data["host"]?.toString() ?: "127.0.0.1"
        require(host in listOf("127.0.0.1", "0.0.0.0")) { "Invalid host" }
        val entry = data["entryPath"]?.toString().orEmpty()
        val env = JSONObject()
        (data["environment"] as? Map<*, *>)?.forEach { (key, value) ->
            val k = key.toString()
            require(value is String) { "INVALID_CONFIG: Invalid environment value" }
            EnvironmentManager.validateVariable(k, value)
            env.put(k, value)
        }
        return JSONObject().put("name", name).put("port", port).put("host", host).put("entryPath", entry).put("environment", env).also { cfg ->
            for (key in listOf("launchMode", "entryPoint", "workingDirectory", "scriptName", "nodeArguments", "scriptArguments", "trustedNpmScripts")) {
                if (key in data) cfg.put(key, JSONObject.wrap(data[key]))
            }
            LaunchConfig(root, cfg)
        }
    }
    fun inspect(uri: String) = importer.inspect(uri)
    fun discard(id: String) = importer.discard(id)
    fun commit(inspectionId: String, data: Map<*, *>): String {
        val root = importer.root(inspectionId)
        val config = validate(data, root)
        return try { register(root, config, root) } finally { importer.discard(inspectionId) }
    }

    internal fun registerGit(root: File, data: Map<*, *>): String {
        val config = validate(data, root)
        val working = LaunchConfig(root, config).directory
        config.put("managedGitImport", true)
        return register(root, config, working)
    }

    private fun register(root: File, config: JSONObject, packageRoot: File): String {
        val pkgFile = File(packageRoot, "package.json")
        require(pkgFile.isFile && pkgFile.length() <= 1024 * 1024 && pkgFile.canonicalFile == pkgFile.absoluteFile) {
            "PACKAGE_NOT_FOUND: Provide a regular package.json in the project working directory."
        }
        val pkg = JSONObject(pkgFile.readText())
        val id = UUID.randomUUID().toString()
        val target = folder(id)
        check(target.mkdir()) { "Cannot reserve project directory" }
        val destination = File(target, "source")
        try {
            require(root.renameTo(destination)) { "Cannot move imported project" }
            config.put("packageName", pkg.optString("name")).put("version", pkg.optString("version"))
            val hasDeps = listOf("dependencies", "devDependencies", "optionalDependencies").any { (pkg.optJSONObject(it)?.length() ?: 0) > 0 }
            config.put("dependencyState", if (hasDeps) "NEEDS_INSTALL" else "READY")
            val legacy = config.remove("environment") as? JSONObject
            store.runInTransaction {
                db.put(ProjectRow(id, config.toString()))
                environment.saveLegacy(id, legacy)
            }
        } catch (failure: Exception) {
            if (!destination.exists() || destination.renameTo(root)) target.delete()
            throw failure
        }
        return id
    }
    fun update(id: String, data: Map<*, *>) {
        val old = config(id)
        val patch = data.entries.associate { it.key.toString() to it.value }.toMutableMap()
        if ("entryPath" in patch && "entryPoint" !in patch) patch["entryPoint"] = patch["entryPath"]
        val merged = old.toMap() + patch
        val validated = validate(merged, source(id))
        val legacyValues = validated.remove("environment") as? JSONObject
        validated.keys().forEach { old.put(it, validated.get(it)) }
        for (key in listOf("restartPolicy", "enabled", "restoreTunnelAfterRecovery", "startupTimeoutMs", "shutdownTimeoutMs", "healthCheck", "autoStartOnBoot", "startupDelaySeconds", "restoreTunnel")) {
            if (key in data) old.put(key, JSONObject.wrap(data[key]))
        }
        RestartPolicy.read(old.optJSONObject("restartPolicy"))
        HealthConfig.read(old.optJSONObject("healthCheck"))
        require(old.optInt("startupDelaySeconds", 15) in 0..300) { "INVALID_CONFIG: Boot delay must be 0 to 300 seconds" }
        require(old.optLong("startupTimeoutMs", 20000) in 100L..120000L &&
            old.optLong("shutdownTimeoutMs", 5000) in 100L..120000L) { "INVALID_CONFIG: Invalid timeout" }
        store.runInTransaction {
            db.put(ProjectRow(id, old.toString()))
            environment.saveLegacy(id, legacyValues)
        }
    }
    fun remove(id: String) {
        config(id)
        store.runInTransaction {
            db.remove(id)
            store.packages().removeProject(id)
        }
        folder(id).deleteRecursively()
    }

    internal fun listForGit() = db.all().map { it.id to JSONObject(it.configuration).optString("name") }

    fun orphanCount(ids: Set<String>) = projects.listFiles().orEmpty().count { it.isDirectory && it.name !in ids }
}
