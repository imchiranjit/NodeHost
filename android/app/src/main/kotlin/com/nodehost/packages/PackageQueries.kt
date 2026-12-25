package com.nodehost.packages

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class PackageQueries(
    private val commands: NpmCommandExecutor, private val registry: RegistryConfiguration,
) {
    private val client = PackageRegistryClient()

    fun search(project: String, args: Map<*, *>, request: RegistryQuery): Map<String, Any?> {
        val text = (args["query"] as? String)?.trim().orEmpty()
        if (text.length !in 1..160 || text.any { it.isISOControl() })
            packageError("PACKAGE_SPEC_INVALID", "Enter a keyword or scoped package name.")
        val offset = args["offset"]?.toString()?.toIntOrNull() ?: if (args["offset"] == null) 0 else -1
        if (offset !in 0..2475) packageError("PACKAGE_SPEC_INVALID", "The search offset is outside the supported range.")
        val scope = text.substringBefore('/').takeIf { text.startsWith('@') && '/' in text } ?: ""
        val route = registry.route(project, RegistryUrl.scope(scope))
        val result = client.search(route, text, offset, request)
        request.check()
        if (offset == 0) registry.recent(project, "search", text)
        return result
    }

    fun test(project: String, args: Map<*, *>) = client.ping(registry.route(project, RegistryUrl.scope(args["scope"])))

    fun metadata(project: String, root: File, folder: File, args: Map<*, *>, remember: Boolean): Map<String, Any?> {
        val name = PackageSpec.name(args["name"])
        val requested = PackageSpec.version(args["version"])
        val route = registry.route(project, scope(name))
        val document = client.packument(route, name)
        val versions = document.optJSONObject("versions")
            ?: packageError("PACKAGE_NOT_FOUND", "The registry provided no published versions.")
        val tags = document.optJSONObject("dist-tags").stringFields(80)
        val requestedExact = requested?.let { tags[it] ?: it }
        val selection = inspect(root, folder, JSONObject()
            .put("specs", JSONArray(listOf(mapOf("name" to name, "version" to requested))))
            .put("versions", JSONArray(versions.keys().asSequence().take(15000).toList()))
            .put("range", requestedExact))
        val selected = (if (requestedExact == null) tags["latest"] ?: selection.optJSONArray("versions")?.optString(0)
            else if (versions.has(requestedExact)) requestedExact else selection.text("matching", 128))
            ?.takeIf(String::isNotEmpty)
            ?: packageError("PACKAGE_NOT_FOUND", "No published version matches this version or tag.")
        val abbreviated = versions.optJSONObject(selected)
            ?: packageError("PACKAGE_NOT_FOUND", "No published version matches this version or tag.")
        val release = if (remember) {
            try { client.version(route, name, selected) }
            catch (error: PackageFailure) {
                if (error.code != "PACKAGE_NOT_FOUND") throw error
                abbreviated
            }
        } else abbreviated
        val readme = release.text("readme", 50000) ?: document.text("readme", 50000)
            ?: if (remember && versions.length() < 500) client.readme(route, name) else null
        val engine = release.optJSONObject("engines")?.text("node", 128)
        val analysis = inspect(root, folder, JSONObject().put("engine", engine))
        val manifest = runCatching { PackageManifest(root) }.getOrNull()
        if (remember) registry.recent(project, "viewed", name)
        val repository = release.optJSONObject("repository")?.text("url", 1024) ?: release.text("repository", 1024)
        return mapOf("name" to name, "version" to selected, "latest" to tags["latest"],
            "versions" to selection.optJSONArray("versions").strings(2000), "tags" to tags,
            "description" to (release.text("description", 1000) ?: document.text("description", 1000)),
            "installed" to manifest?.installedVersion(name), "locked" to manifest?.lockedVersion(name),
            "declared" to manifest?.declared?.filter { it.name == name }?.map { mapOf("range" to it.range, "category" to it.type.name) },
            "license" to release.text("license"), "repository" to PackageInspection.safeLink(repository),
            "homepage" to PackageInspection.safeLink(release.text("homepage", 1024)),
            "publisher" to release.optJSONObject("_npmUser")?.text("name", 100),
            "maintainers" to document.optJSONArray("maintainers")?.let { maintainers ->
                (0 until minOf(20, maintainers.length())).mapNotNull { maintainers.optJSONObject(it)?.text("name", 120) }
            },
            "dependencies" to release.optJSONObject("dependencies").stringFields(100),
            "peerDependencies" to release.optJSONObject("peerDependencies").stringFields(100),
            "optionalDependencies" to release.optJSONObject("optionalDependencies").stringFields(100),
            "engine" to engine, "os" to release.optJSONArray("os").strings(30), "cpu" to release.optJSONArray("cpu").strings(30),
            "deprecated" to release.text("deprecated", 1000),
            "bytes" to release.optJSONObject("dist")?.optLong("unpackedSize")?.takeIf { it > 0 },
            "publishedAt" to document.optJSONObject("time")?.text(selected, 50),
            "readme" to readme,
            "warnings" to warnings(release, selected, analysis),
            "registry" to route.endpoint.url)
    }

    fun warnings(release: JSONObject, version: String, analysis: JSONObject): List<String> = buildList {
        if (analysis.opt("satisfiesEngine") == false) add("ENGINE_MISMATCH")
        val os = release.optJSONArray("os").strings(30)
        val cpu = release.optJSONArray("cpu").strings(30)
        if (!allowed(os, "android") || !allowed(cpu, "arm64")) add("PLATFORM_MISMATCH")
        if (release.text("deprecated") != null) add("DEPRECATED")
        if ('-' in version.substringBefore('+')) add("PRERELEASE")
        val scripts = release.optJSONObject("scripts")
        val indicators = (release.optJSONObject("dependencies").stringFields(150).keys +
            release.optJSONObject("optionalDependencies").stringFields(150).keys +
            listOfNotNull(scripts?.text("install"), scripts?.text("preinstall"), scripts?.text("postinstall"))).joinToString(" ")
        if (release.optBoolean("gypfile") || Regex("node-gyp|prebuild|node-pre-gyp|node-addon-api|node-gyp-build|cmake-js",
                RegexOption.IGNORE_CASE).containsMatchIn(indicators)) add("POTENTIAL_NATIVE_REQUIREMENT")
        if (release.optBoolean("hasInstallScript") || listOf("preinstall", "install", "postinstall").any { scripts?.has(it) == true })
            add("LIFECYCLE_SCRIPTS")
        if (isEmpty()) add(if (release.optJSONObject("engines")?.has("node") == true && analysis.isNull("satisfiesEngine"))
            "UNKNOWN" else "METADATA_COMPATIBLE")
    }

    private fun allowed(values: List<String>, target: String): Boolean =
        "!$target" !in values && (values.none { !it.startsWith('!') } || target in values || "any" in values)

    fun npmTree(root: File, folder: File, token: NpmCancellation = NpmCancellation()): JSONObject {
        val result = commands.run(root, folder, emptyList(), listOf("ls", "--all", "--long"),
            cancellation = token, network = NetworkMode.OFFLINE)
        val data = result.json()
        if (data != null && (result.exit == 0 || data.optJSONObject("error")?.optString("code") == "ELSPROBLEMS")) return data
        if (result.truncated) packageError("PACKAGE_RESPONSE_TOO_LARGE", "npm ls exceeded the supported output size.")
        result.assertSuccess()
        packageError("PACKAGE_MANIFEST_INVALID", "npm did not report a dependency tree. Check package.json and the lockfile.")
    }

    fun outdated(project: String, root: File, folder: File, token: NpmCancellation = NpmCancellation(),
                 network: NetworkMode = NetworkMode.ONLINE): List<Map<String, Any?>> {
        val manifest = PackageManifest(root)
        manifest.checkNpm(false)
        if (manifest.workspace)
            packageError("PACKAGE_WORKSPACE_UNSUPPORTED", "Workspace update checks are unavailable in project-root mode.")
        val result = commands.run(root, folder, registry.routes(project), listOf("outdated"), cancellation = token, network = network)
        val data = result.json()
        if (result.exit !in 0..1 || data == null || data.has("error")) {
            result.assertSuccess()
            packageError("REGISTRY_UNREACHABLE", "npm returned no usable outdated package report.")
        }
        val rows = data.keys().asSequence().take(1000).mapNotNull { name ->
            val row = data.optJSONObject(name) ?: return@mapNotNull null
            mapOf("name" to name.take(214), "installed" to row.text("current", 128),
                "wanted" to row.text("wanted", 128), "latest" to row.text("latest", 128), "locked" to manifest.lockedVersion(name),
                "declared" to manifest.declared.firstOrNull { it.name == name }?.range)
        }.toList()
        val comparisons = rows.flatMap { row -> listOf("wanted", "latest").map { target ->
            mapOf("current" to (row["installed"] ?: row["locked"]), "target" to row[target])
        } }
        val computed = inspect(root, folder, JSONObject().put("comparisons", JSONArray(comparisons)), token).optJSONArray("comparisons")
        return rows.mapIndexed { index, row ->
            val wanted = computed?.optJSONObject(2 * index)
            val latest = computed?.optJSONObject(2 * index + 1)
            row + mapOf("wantedChange" to wanted?.text("difference"), "latestChange" to latest?.text("difference"),
                "wantedMajor" to wanted?.optBoolean("major"), "latestMajor" to latest?.optBoolean("major"))
        }
    }

    fun explain(root: File, folder: File, value: Any?): List<Map<String, Any?>> {
        PackageManifest(root).checkNpm(false)
        val name = PackageSpec.name(value)
        val result = commands.run(root, folder, emptyList(), listOf("explain", "--", name), network = NetworkMode.OFFLINE)
        if (result.exit == 1 && "No dependencies found" in result.err) return emptyList()
        result.assertSuccess()
        val rows = runCatching { JSONArray(result.out) }.getOrNull() ?: return emptyList()
        return (0 until minOf(rows.length(), 100)).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val dependents = row.optJSONArray("dependents")
            mapOf("name" to row.text("name"), "version" to row.text("version"), "location" to row.text("location"),
                "dependents" to (0 until minOf(dependents?.length() ?: 0, 20)).mapNotNull { i ->
                    val dep = dependents?.optJSONObject(i) ?: return@mapNotNull null
                    mapOf("type" to dep.text("type"), "spec" to dep.text("spec"), "from" to dep.optJSONObject("from")?.text("name"))
                })
        }
    }

    fun inspect(root: File, folder: File, input: JSONObject, token: NpmCancellation = NpmCancellation()): JSONObject {
        val result = commands.run(root, folder, emptyList(), emptyList(), token,
            network = NetworkMode.OFFLINE, timeout = 30, inspect = input)
        result.assertSuccess()
        return result.json() ?: packageError("PACKAGE_SPEC_INVALID", "npm could not validate the selected version.")
    }

    companion object {
        fun scope(name: String) = name.substringBefore('/').takeIf { name.startsWith('@') }.orEmpty()
    }
}
