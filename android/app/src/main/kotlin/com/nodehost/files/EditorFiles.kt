package com.nodehost.files

import android.system.OsConstants.S_ISDIR
import org.json.JSONArray
import org.json.JSONObject
import com.nodehost.toMap
import java.io.File
import java.util.concurrent.TimeUnit

internal class EditorFiles(private val files: ProjectFiles) {
    private fun state(name: String) = File(files.privateState(), name)
    private fun draft(path: String): File {
        files.paths.validated(path, true)
        if (path.isEmpty()) fail("INVALID_FILENAME", "Choose a document path.")
        return state("draft-${FilePayload.digest(path.toByteArray())}")
    }

    private fun read(file: File, limit: Int): JSONObject? = if (ProjectPathResolver.stat(file) == null) null
        else JSONObject(FilePayload.decode(FilePayload.bytes(file, limit)))

    fun session() = read(state("session"), 65536)?.toMap() ?: emptyMap()

    fun sessionSave(args: Map<*, *>) {
        val clean = JSONObject()
        for (key in listOf("tabs", "recent")) {
            val entries = (args[key] as? List<*>).orEmpty().take(if (key == "tabs") 8 else 30)
            clean.put(key, JSONArray(entries.mapNotNull { value ->
                val row = value as? Map<*, *> ?: return@mapNotNull null
                val path = row["path"] as? String ?: return@mapNotNull null
                files.paths.validated(path, false)
                JSONObject().put("path", path)
                    .put("line", (row["line"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0)
                    .put("column", (row["column"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0)
                    .put("scroll", (row["scroll"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: 0)
                    .put("horizontal", (row["horizontal"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: 0)
            }))
        }
        val preferences = args["preferences"] as? Map<*, *> ?: emptyMap<String, Any>()
        val options = JSONObject()
        for (key in listOf("wrap", "lineNumbers", "autosave", "retainVersions")) {
            (preferences[key] as? Boolean)?.let { options.put(key, it) }
        }
        for (key in listOf("fontSize", "tabWidth", "editLimit")) {
            (preferences[key] as? Number)?.toInt()?.let { options.put(key, it) }
        }
        clean.put("preferences", options)
        (args["active"] as? String)?.let {
            files.paths.validated(it, false)
            clean.put("active", it)
        }
        val data = clean.toString().toByteArray()
        if (data.size > 65536) fail("FILE_TOO_LARGE", "Editor session is too large.")
        ProjectFiles.atomicPrivate(state("session"), data)
    }

    fun draftRead(path: String) = read(draft(path), FilePayload.MAX_EDIT_LIMIT * 6 + 4096)?.toMap()

    fun draftWrite(path: String, content: String, revision: String) {
        if (content.length > FilePayload.MAX_EDIT_LIMIT || content.toByteArray().size > FilePayload.MAX_EDIT_LIMIT)
            fail("FILE_TOO_LARGE", "Draft exceeds 2 MiB.")
        if (!revision.matches(Regex("[a-f0-9]{64}"))) fail("FILE_CONFLICT", "Draft revision is missing.")
        val file = draft(path)
        val drafts = file.parentFile!!.listFiles().orEmpty().filter { it.name.startsWith("draft-") && it != file }
        val data = JSONObject().put("content", content).put("revision", revision).toString().toByteArray()
        if (drafts.size >= 32 || drafts.sumOf { ProjectPathResolver.stat(it)?.st_size ?: 0 } + data.size > 32L * 1024 * 1024)
            fail("FILE_STORAGE_FULL", "Save or discard existing drafts before adding another.")
        ProjectFiles.atomicPrivate(file, data)
    }

    fun draftDelete(path: String) { draft(path).delete() }

    fun validate(path: String, text: String, node: File, cache: File): Map<String, Any?> {
        files.paths.validated(path, false)
        if (text.length > FilePayload.MAX_EDIT_LIMIT || text.toByteArray().size > FilePayload.MAX_EDIT_LIMIT)
            fail("FILE_TOO_LARGE", "The document exceeds the validation limit.")
        val suffix = path.substringAfterLast('.', "").lowercase()
        if (suffix == "json") return try {
            parseJson(text)
            if (path.substringAfterLast('/') == "package.json") {
                val pkg = JSONObject(text)
                for (key in listOf("scripts", "dependencies", "devDependencies", "optionalDependencies", "peerDependencies")) {
                    if (!pkg.has(key)) continue
                    val obj = pkg.optJSONObject(key) ?: return mapOf("ok" to false, "message" to "$key must be an object.")
                    if (obj.keys().asSequence().any { obj.get(it) !is String })
                        return mapOf("ok" to false, "message" to "$key values must be strings.")
                }
                if (pkg.has("type") && pkg.optString("type") !in setOf("module", "commonjs"))
                    return mapOf("ok" to false, "message" to "type must be module or commonjs.")
            }
            mapOf("ok" to true)
        } catch (error: Exception) {
            mapOf("ok" to false, "message" to (error.message ?: "Invalid JSON").take(600))
        }
        if (suffix !in setOf("js", "mjs", "cjs"))
            return mapOf("ok" to false, "message" to "Syntax checks are available for JSON and JavaScript.")
        if (!node.canExecute()) fail("FILE_OPERATION_FAILED", "The bundled Node.js runtime is unavailable.")
        val stage = java.nio.file.Files.createTempDirectory(cache.toPath(), "nh-check-").toFile()
        try {
            val extension = if (suffix != "js") suffix else jsMode(path)
            val input = File(stage, "document.$extension").apply { writeText(text.removePrefix("\uFEFF")) }
            val diagnostics = File(stage, "diagnostics.txt")
            val builder = ProcessBuilder(node.absolutePath, "--check", input.absolutePath)
                .directory(stage).redirectErrorStream(true).redirectOutput(diagnostics)
            builder.environment().clear()
            val process = builder.start()
            process.outputStream.close()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("FILE_OPERATION_FAILED", "Syntax checking timed out.")
            }
            val message = diagnostics.inputStream().use { String(FilePayload.prefix(it, 8192)) }.replace(input.absolutePath, path)
            return mapOf("ok" to (process.exitValue() == 0), "message" to message)
        } finally { ProjectPathResolver.deleteTree(stage) }
    }

    private fun jsMode(path: String): String {
        val names = ProjectPathResolver.parts(path).dropLast(1)
        for (count in names.size downTo 0) {
            val pkg = ProjectPathResolver.join(names.take(count).joinToString("/"), "package.json")
            val type = try {
                files.paths.entry(pkg) { file ->
                    if (ProjectPathResolver.stat(file) == null) null
                    else JSONObject(FilePayload.decode(FilePayload.bytes(file, FilePayload.EDIT_LIMIT))).optString("type")
                }
            } catch (_: Exception) { null }
            if (type != null) return when (type) { "module" -> "mjs"; "commonjs" -> "cjs"; else -> "js" }
        }
        return "js"
    }

    fun format(text: String): String {
        if (FilePayload.encode(text).size > FilePayload.MAX_EDIT_LIMIT)
            fail("FILE_TOO_LARGE", "The document exceeds the formatting limit.")
        val source = text.removePrefix("\uFEFF")
        parseJson(source)
        val result = StringBuilder()
        var depth = 0
        var quoted = false
        var escaped = false
        var previous = '\u0000'
        fun line() {
            result.append('\n')
            repeat(depth) { result.append("  ") }
        }
        for (char in source) {
            if (quoted) {
                result.append(char)
                if (!escaped && char == '"') quoted = false
                escaped = !escaped && char == '\\'
                continue
            }
            if (char in " \t\r\n") continue
            when (char) {
                '}', ']' -> {
                    depth--
                    if (previous != '{' && previous != '[') line()
                    result.append(char)
                }
                else -> {
                    if (previous == '{' || previous == '[' || previous == ',') line()
                    result.append(char)
                    when (char) {
                        '{', '[' -> depth++
                        ':' -> result.append(' ')
                        '"' -> quoted = true
                    }
                }
            }
            if (result.length > FilePayload.MAX_EDIT_LIMIT) fail("FILE_TOO_LARGE", "Formatted document exceeds 2 MiB.")
            previous = char
        }
        return result.append('\n').toString()
    }

    // Android's JSONTokener is lenient; use a strict reader for syntax validation.
    private fun parseJson(text: String) {
        val source = text.removePrefix("\uFEFF")
        // Wrap to support primitive roots on Android versions that expect an array or object.
        android.util.JsonReader(("[" + source + "]").reader()).use { wrapped ->
            wrapped.beginArray()
            strictJsonValue(wrapped, 0)
            wrapped.endArray()
            if (wrapped.peek() != android.util.JsonToken.END_DOCUMENT) fail("FILE_OPERATION_FAILED", "Unexpected text after the JSON value.")
        }
    }

    private fun strictJsonValue(reader: android.util.JsonReader, depth: Int) {
        if (depth >= 100) fail("FILE_TOO_LARGE", "JSON nesting exceeds 100 levels.")
        when (reader.peek()) {
            android.util.JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                while (reader.hasNext()) { reader.nextName(); strictJsonValue(reader, depth + 1) }
                reader.endObject()
            }
            android.util.JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) strictJsonValue(reader, depth + 1)
                reader.endArray()
            }
            android.util.JsonToken.STRING, android.util.JsonToken.NUMBER -> reader.nextString()
            android.util.JsonToken.BOOLEAN -> reader.nextBoolean()
            android.util.JsonToken.NULL -> reader.nextNull()
            else -> fail("FILE_OPERATION_FAILED", "Expected a JSON value.")
        }
    }
}
