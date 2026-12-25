package com.nodehost.files

import android.system.OsConstants.S_ISDIR

internal class FileSearch(private val files: ProjectFiles) {
    fun scan(args: Map<*, *>, budget: FileBudget, replacing: Boolean): Map<String, Any> {
        val query = args["query"] as? String ?: ""
        if (query.isEmpty() || query.length > 256 || '\n' in query || '\r' in query)
            fail("INVALID_FILENAME", "Enter a single-line search between 1 and 256 characters.")
        val ignoreCase = args["caseSensitive"] != true
        val wholeWord = args["wholeWord"] == true
        val replacement = (args["replacement"] as? String).orEmpty()
        if (replacement.length > 4096) fail("FILE_TOO_LARGE", "Replacement exceeds 4,096 characters.")
        val filter = (args["extensions"] as? String).orEmpty().split(',', ' ').map { it.trimStart('.').lowercase() }
            .filter { it.isNotEmpty() }.toSet()
        val matches = ArrayList<Map<String, Any>>()
        val changes = ArrayList<Map<String, Any>>()
        val limit = if (replacing) 100 else 500
        var truncated = false
        try {
            files.walk("", budget, { it !in setOf("node_modules", ".git") && !ProjectPathResolver.sourceSecret(it) }) { path, file, info ->
                if (S_ISDIR(info.st_mode) || info.st_size > FilePayload.EDIT_LIMIT ||
                    filter.isNotEmpty() && file.extension.lowercase() !in filter) return@walk
                val data = try { FilePayload.bytes(file, FilePayload.EDIT_LIMIT) } catch (_: FileFailure) { return@walk }
                budget.bytes(data.size)
                val text = try { FilePayload.decode(data) } catch (_: FileFailure) { return@walk }
                var from = 0
                var line = 1
                var lineStart = 0
                var lineEnd = 0
                var count = 0
                while (from <= text.length) {
                    budget.check()
                    val index = text.indexOf(query, from, ignoreCase)
                    if (index < 0) break
                    val end = index + query.length
                    from = end
                    if (wholeWord && (word(text.getOrNull(index - 1)) || word(text.getOrNull(end)))) continue
                    count++
                    if (!replacing) {
                        while (lineEnd <= index) {
                            lineStart = if (lineEnd == 0 && line == 1) 0 else lineEnd
                            if (lineStart > 0) line++
                            lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length + 1 else it + 1 }
                        }
                        matches.add(mapOf("path" to path, "line" to line, "column" to (index - lineStart + 1),
                            "context" to text.substring(maxOf(lineStart, index - 80), minOf(text.length, lineEnd, end + 80)).trimEnd()))
                        if (matches.size >= limit) throw SearchLimit()
                    }
                }
                if (replacing && count > 0) {
                    changes.add(mapOf("path" to path, "count" to count, "revision" to FilePayload.digest(data)))
                    if (changes.size >= limit) throw SearchLimit()
                }
            }
        } catch (_: SearchLimit) {
            truncated = true
        } catch (error: FileFailure) {
            if (error.code != "FILE_TOO_LARGE") throw error
            truncated = true
        }
        return mapOf("results" to if (replacing) changes else matches, "truncated" to truncated)
    }

    fun replace(text: String, query: String, replacement: String, caseSensitive: Boolean, wholeWord: Boolean): String {
        if (query.isEmpty() || query.length > 256 || replacement.length > 4096)
            fail("INVALID_FILENAME", "Invalid search or replacement length.")
        val result = StringBuilder()
        var from = 0
        var copied = 0
        while (from <= text.length) {
            val index = text.indexOf(query, from, !caseSensitive)
            if (index < 0) break
            from = index + query.length
            if (wholeWord && (word(text.getOrNull(index - 1)) || word(text.getOrNull(from)))) continue
            if (result.length + index - copied + replacement.length > FilePayload.EDIT_LIMIT)
                fail("FILE_TOO_LARGE", "Replacement would exceed the editing limit.")
            result.append(text, copied, index).append(replacement)
            copied = from
        }
        return result.append(text, copied, text.length).toString()
    }

    private fun word(char: Char?) = char != null && (char.isLetterOrDigit() || char == '_')
    private class SearchLimit : RuntimeException()
}
