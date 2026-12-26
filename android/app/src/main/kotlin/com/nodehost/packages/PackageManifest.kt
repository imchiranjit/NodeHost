package com.nodehost.packages

import com.nodehost.RuntimeManager
import com.nodehost.files.ProjectPathResolver
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class DeclaredDependency(val name: String, val range: String, val type: DependencyType)

internal class PackageManifest(val root: File) {
    init {
        if (!root.isDirectory || root.canonicalFile != root.absoluteFile)
            packageError("PACKAGE_MANIFEST_INVALID", "The project root must be a real directory.")
    }

    val manifest by lazy { requireNotNull(parse("package.json", required = true)) }
    val lock by lazy { parse("npm-shrinkwrap.json") ?: parse("package-lock.json") }
    val workspace get() = manifest.has("workspaces")
    val declared: List<DeclaredDependency> by lazy {
        buildList {
            for (type in DependencyType.entries) {
                if (!manifest.has(type.section)) continue
                val section = manifest.optJSONObject(type.section)
                    ?: packageError("PACKAGE_MANIFEST_INVALID", "${type.section} must be a JSON object.")
                for (name in section.keys()) {
                    val range = section.opt(name) as? String
                        ?: packageError("PACKAGE_MANIFEST_INVALID", "Dependency versions must be strings. Edit package.json and retry.")
                    add(DeclaredDependency(name, range, type))
                    if (size > 5000) packageError("PACKAGE_MANIFEST_INVALID", "This project exceeds 5,000 direct dependency declarations.")
                }
            }
        }
    }

    fun lockedVersion(name: String): String? = lock?.let {
        (it.optJSONObject("packages")?.optJSONObject("node_modules/$name")
            ?: it.optJSONObject("dependencies")?.optJSONObject(name))?.optString("version")?.takeIf(String::isNotBlank)
    }

    fun installedVersion(name: String): String? =
        if (runCatching { PackageSpec.name(name) }.isFailure) null else versionAt("node_modules/$name")

    fun versionAt(relative: String): String? {
        if (!relative.startsWith("node_modules/") || runCatching { ProjectPathResolver.parts(relative) }.isFailure)
            return null
        val file = File(root, "$relative/package.json")
        return runCatching {
            if (file.canonicalFile != file.absoluteFile || !file.isFile) return null
            JSONObject(read(file, 1024 * 1024).decodeToString()).optString("version").takeIf(String::isNotBlank)
        }.getOrNull()
    }

    fun checkNpm(mutation: Boolean) {
        if (configState(root) == "BLOCKED")
            packageError("REGISTRY_CONFIG_INVALID", "Remove active entries from the imported .npmrc and configure npm in Registry settings.")
        val hasWorkspaces = workspace
        if (mutation && hasWorkspaces)
            packageError("PACKAGE_WORKSPACE_UNSUPPORTED", "Workspace projects are read-only in the package manager.")
        val modules = File(root, "node_modules")
        if (Files.exists(modules.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            (!modules.isDirectory || modules.canonicalFile != modules.absoluteFile))
            packageError("PACKAGE_MANIFEST_INVALID", "Replace the linked or invalid node_modules directory before using npm.")
    }

    fun hashes(): Map<String, String?> = inputs.associateWith { name ->
        bytes(name)?.let { RuntimeManager.hash(it.inputStream()) }
    }

    fun backup(folder: File, id: String): File {
        val store = File(folder, "package-recovery").apply { mkdirs() }
        // Retain a small number of project-private manifest sets.
        store.listFiles().orEmpty().sortedByDescending(File::lastModified).drop(4)
            .forEach { ProjectPathResolver.deleteTree(it) }
        val target = File(store, id)
        check(target.mkdir())
        try {
            inputs.forEach { name -> bytes(name)?.let { File(target, name).writeBytes(it) } }
            File(target, ".complete").writeText("1")
        } catch (e: Exception) {
            ProjectPathResolver.deleteTree(target)
            throw e
        }
        return target
    }

    fun restore(backup: File) {
        if (backup.canonicalFile != backup.absoluteFile || !File(backup, ".complete").isFile)
            packageError("PACKAGE_RECOVERY_UNAVAILABLE", "The bounded manifest recovery copy has expired.")
        inputs.forEach { name ->
            bytes(name) // Reject links and non-regular targets.
            val destination = File(root, name)
            val saved = File(backup, name)
            if (!saved.isFile) Files.deleteIfExists(destination.toPath())
            else {
                val stage = Files.createTempFile(root.toPath(), ".nh-manifest-", ".tmp")
                try {
                    Files.write(stage, read(saved, limit(name)))
                    Files.move(stage, destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(stage)
                }
            }
        }
    }

    private fun bytes(name: String): ByteArray? {
        val target = File(root, name)
        if (ProjectPathResolver.stat(target) == null) return null
        return read(target, limit(name))
    }

    private fun parse(name: String, required: Boolean = false): JSONObject? {
        return try {
            bytes(name)?.let { JSONObject(it.decodeToString(throwOnInvalidSequence = true)) }
                ?: if (required) packageError("PACKAGE_MANIFEST_INVALID", "Create a valid package.json in the project root.") else null
        } catch (_: Exception) {
            packageError("PACKAGE_MANIFEST_INVALID", "Open $name in Files and fix its JSON syntax or replace the invalid file.")
        }
    }

    companion object {
        val inputs = listOf("package.json", "package-lock.json", "npm-shrinkwrap.json")
        private fun limit(name: String) = if (name == "package.json") 1024 * 1024 else 16 * 1024 * 1024
        private fun read(file: File, limit: Int): ByteArray {
            if (file.length() > limit)
                packageError("PACKAGE_MANIFEST_INVALID", "${file.name} exceeds the supported size.")
            return ProjectPathResolver.read(file).use { input ->
                val output = java.io.ByteArrayOutputStream(minOf(file.length().toInt(), 65536))
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > limit)
                        packageError("PACKAGE_MANIFEST_INVALID", "${file.name} exceeds the supported size.")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }

        fun configState(root: File): String = runCatching {
            val file = File(root, ".npmrc")
            if (ProjectPathResolver.stat(file) == null) "ABSENT"
            else if (read(file, 32 * 1024).decodeToString().lineSequence().any {
                val trimmed = it.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith(";")
            }) "BLOCKED" else "COMMENTS_ONLY"
        }.getOrDefault("BLOCKED")
    }
}
