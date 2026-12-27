package com.nodehost

import android.content.Context
import android.net.Uri
import org.apache.commons.compress.archivers.zip.ZipFile
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

class Importer(private val ctx: Context, private val base: File) {
    private val staging = File(base, "staging").apply { mkdirs() }
    fun dir(id: String): File {
        require(UUID.fromString(id).toString() == id) { "Invalid inspection ID" }
        return File(staging, id)
    }
    fun inspect(uri: String): Map<String, Any?> {
        val id = UUID.randomUUID().toString()
        val stage = dir(id).apply { mkdirs() }
        val zip = File(stage, "input.zip")
        val source = File(stage, "source").apply { mkdirs() }
        try {
            ctx.contentResolver.openInputStream(Uri.parse(uri))!!.use { input ->
                zip.outputStream().use { output ->
                    val buf = ByteArray(65536); var total = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        total += n; require(total <= 250L * 1024 * 1024) { "Archive exceeds 250 MiB" }
                        output.write(buf, 0, n)
                    }
                }
            }
            ZipFile.builder().setFile(zip).get().use { archive ->
                val entries = archive.entries
                val names = hashSetOf<String>()
                var count = 0; var expanded = 0L
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val raw = entry.name.trimEnd('/')
                    require(++count <= 30000) { "Too many archive entries" }
                    require(raw.isNotBlank() && !raw.startsWith("/") && !raw.contains('\\') &&
                        !raw.contains(':') && raw.split('/').none { it.isBlank() || it == "." || it == ".." }) { "Unsafe ZIP path" }
                    require(!entry.isUnixSymlink && ((entry.unixMode and 0xf000) in listOf(0, 0x4000, 0x8000))) { "Links and special entries are unsupported" }
                    require(names.add(raw.lowercase(Locale.ROOT))) { "Duplicate archive entry" }
                    val out = File(source, raw).canonicalFile
                    require(out.path.startsWith(source.canonicalPath + File.separator)) { "Unsafe ZIP path" }
                    if (entry.isDirectory) { require(out.mkdirs() || out.isDirectory); continue }
                    require(!out.exists()) { "Conflicting ZIP path" }
                    out.parentFile!!.mkdirs()
                    archive.getInputStream(entry).use { input ->
                        out.outputStream().use { output ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                expanded += n; require(expanded <= 1024L * 1024 * 1024) { "Expanded ZIP exceeds 1 GiB" }
                                output.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
            zip.delete()
            val root = if (File(source, "package.json").isFile) source else {
                val candidates = source.listFiles().orEmpty().filter { it.isDirectory && File(it, "package.json").isFile }
                require(candidates.size == 1) { "Expected package.json at ZIP root or exactly one wrapper directory" }
                candidates.single()
            }
            val metadata = inspectSource(root)
            File(stage, "root.txt").writeText(root.relativeTo(source).path)
            return metadata + ("inspectionId" to id)
        } catch (e: Exception) { stage.deleteRecursively(); throw e }
    }
    fun root(id: String): File {
        val stage = dir(id)
        return File(File(stage, "source"), File(stage, "root.txt").readText()).canonicalFile
    }
    fun discard(id: String) { dir(id).deleteRecursively() }
    companion object {
        fun inspectSource(root: File): Map<String, Any?> {
        val pkgFile = File(root, "package.json")
        require(pkgFile.length() <= 1024 * 1024) { "package.json too large" }
        val pkg = JSONObject(pkgFile.readText())
        val scripts = pkg.optJSONObject("scripts") ?: JSONObject()
        val candidates = linkedSetOf<String>()
        // Detect simple npm scripts, avoiding shell interpretation.
        scripts.keys().forEach { key ->
            val script = scripts.optString(key)
            val match = Regex("^node\\s+([A-Za-z0-9_./-]+)$").matchEntire(script.trim())
            if (match != null) candidates.add(match.groupValues[1])
        }
        candidates.add(pkg.optString("main"))
        candidates.addAll(listOf("server.js", "index.js", "app.js", "server.mjs", "index.mjs"))
        val valid = candidates.filter { it.isNotBlank() && runCatching { entry(root, it).isFile }.getOrDefault(false) }
        return mapOf("name" to pkg.optString("name", "Node project"),
            "version" to pkg.optString("version"), "scripts" to scripts.toMap(),
            "engines" to (pkg.optJSONObject("engines") ?: JSONObject()).toMap(),
            "dependencies" to (pkg.optJSONObject("dependencies") ?: JSONObject()).toMap(), "hasDependencies" to listOf("dependencies", "devDependencies", "optionalDependencies").any { (pkg.optJSONObject(it)?.length() ?: 0) > 0 }, "entries" to valid)
        }

        fun entry(root: File, path: String): File {
            require(path.isNotBlank() && !File(path).isAbsolute)
            val file = File(root, path).canonicalFile
            require(file.path.startsWith(root.canonicalPath + File.separator)) { "Entry outside project" }
            return file
        }
    }
}
