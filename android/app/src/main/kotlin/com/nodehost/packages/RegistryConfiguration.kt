package com.nodehost.packages

import com.nodehost.EnvironmentSecrets
import com.nodehost.EnvironmentVariableRow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class RegistryRoute(val scope: String, val endpoint: RegistryUrl, val credential: PackageSettingRow?) {
    fun token(): String? = credential?.let {
        try {
            EnvironmentSecrets.decode(EnvironmentVariableRow("registry:${it.owner}", "${it.key}:${it.value}",
                requireNotNull(it.ciphertext), requireNotNull(it.iv)))
        } catch (_: Exception) {
            packageError("REGISTRY_AUTH_REQUIRED", "Unlock the device or replace the stored registry token.")
        }
    }

    fun snapshot() = mapOf("scope" to scope, "url" to endpoint.url, "token" to if (credential != null) "••••••••" else null)
}

internal class RegistryConfiguration(private val dao: PackageDao) {
    companion object { private const val APP = "@application" }

    fun routes(project: String): List<RegistryRoute> {
        val rows = dao.settings(APP).associateBy { it.key } + dao.settings(project).associateBy { it.key }
        val addresses = mapOf("registry:" to PackageSettingRow(APP, "registry:", RegistryUrl.PUBLIC)) +
            rows.filterKeys { it.startsWith("registry:") }
        return addresses.map { (key, row) ->
            val scope = key.removePrefix("registry:")
            val auth = rows["token:$scope"]?.takeIf { it.value == row.value && it.owner == project }
            RegistryRoute(scope, RegistryUrl.parse(row.value), auth)
        }
    }

    fun fingerprint(project: String): String? {
        val effective = routes(project).sortedBy { it.scope }
        if (effective.size == 1 && effective.first().endpoint.url == RegistryUrl.PUBLIC) return null
        return effective.joinToString("\n") { "${it.scope}=${it.endpoint.url}" }
    }

    fun route(project: String, scope: String): RegistryRoute {
        val routes = routes(project)
        return routes.firstOrNull { it.scope == scope } ?: routes.first { it.scope.isEmpty() }
    }

    fun view(project: String, root: File) = mapOf(
        "registries" to routes(project).map { route ->
            val projectOverride = dao.setting(project, "registry:${route.scope}") != null
            route.snapshot() + ("source" to if (projectOverride) "PROJECT" else "APPLICATION")
        },
        "importedConfig" to PackageManifest.configState(root),
        "trustedScripts" to (dao.setting(project, "lifecycle")?.value == "trusted"),
    )

    fun edit(project: String, method: String, args: Map<*, *>) {
        val scope = RegistryUrl.scope(args["scope"])
        val owner = if (args.bool("applicationDefault")) APP else project
        when (method) {
            "configure" -> {
                val endpoint = RegistryUrl.parse(args["url"])
                val key = "registry:$scope"
                if (dao.setting(owner, key)?.value != endpoint.url) dao.remove(owner, "token:$scope")
                dao.put(PackageSettingRow(owner, key, endpoint.url))
            }
            "remove" -> {
                dao.remove(owner, "token:$scope")
                dao.remove(owner, "registry:$scope")
            }
            "setCredential" -> {
                if (owner == APP) packageError("REGISTRY_CONFIG_INVALID", "Registry tokens are project-specific.")
                val route = route(project, scope)
                if (route.scope != scope || route.endpoint.url == RegistryUrl.PUBLIC)
                    packageError("REGISTRY_CONFIG_INVALID", "Configure a custom project registry for this credential.")
                if (routes(project).any { it.scope != scope && it.endpoint.uri == route.endpoint.uri })
                    packageError("REGISTRY_CONFIG_INVALID", "Use a distinct registry URL for each authenticated scope.")
                val token = args["token"]
                if (token !is String || !Regex("[A-Za-z0-9._~+/=:-]{8,2048}").matches(token))
                    packageError("REGISTRY_CONFIG_INVALID", "Enter a valid bearer token.")
                val key = "token:$scope"
                val encrypted = EnvironmentSecrets.encode("registry:$project", "$key:${route.endpoint.url}", token, true)
                dao.put(PackageSettingRow(project, key, route.endpoint.url, encrypted.value, encrypted.iv))
            }
            "removeCredential" -> dao.remove(project, "token:$scope")
            "lifecycle" -> {
                if (args.bool("trusted") && !args.bool("confirmed"))
                    packageError("TRUST_REQUIRED", "Confirm that this project and its dependencies may run scripts.")
                if (args.bool("trusted")) dao.put(PackageSettingRow(project, "lifecycle", "trusted"))
                else dao.remove(project, "lifecycle")
            }
        }
    }

    @Synchronized
    fun recent(project: String, kind: String, value: String? = null): List<String> {
        val key = "recent:$kind"
        val old = dao.setting(project, key)?.value?.let(::JSONArray)
        val saved = (0 until (old?.length() ?: 0)).map { requireNotNull(old).getString(it) }
        if (value == null) return saved
        return (listOf(value) + saved.filter { it != value }).take(20).also {
            dao.put(PackageSettingRow(project, key, JSONArray(it).toString()))
        }
    }
}
