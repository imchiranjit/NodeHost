package com.nodehost.git

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal fun ByteArray.gitText(): String = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(this)).toString()
} catch (_: java.nio.charset.CharacterCodingException) {
    gitError("GIT_ENCODING_UNSUPPORTED", "This result contains filenames or text outside UTF-8.")
}

internal fun ByteArray.gitRecords() = gitText().split('\u0000').let { if (it.last().isEmpty()) it.dropLast(1) else it }

internal data class GitChange(val path: String, val index: String, val worktree: String,
                              val kind: String, val original: String? = null) {
    fun wire() = mapOf("path" to path, "index" to index, "worktree" to worktree, "kind" to kind,
        "originalPath" to original, "sensitive" to GitPolicy.sensitive(path))
}

internal class GitStatus(bytes: ByteArray, root: File? = null) {
    private val headers = mutableMapOf<String, String>()
    val changes = mutableListOf<GitChange>()
    val token: String
    val branch get() = headers["branch.head"]?.takeUnless { it == "(detached)" }
    val head get() = headers["branch.oid"]?.takeUnless { it == "(initial)" }
    val upstream get() = headers["branch.upstream"]
    private val divergence get() = headers["branch.ab"]?.split(' ').orEmpty()
    val ahead get() = divergence.getOrNull(0)?.removePrefix("+")?.toIntOrNull()
    val behind get() = divergence.getOrNull(1)?.removePrefix("-")?.toIntOrNull()
    val dirty get() = changes.any { it.kind != "ignored" }

    init {
        val records = bytes.gitRecords().iterator()
        while (records.hasNext()) {
            val row = records.next()
            when (row.firstOrNull()) {
                '#' -> row.removePrefix("# ").let { headers[it.substringBefore(' ')] = it.substringAfter(' ') }
                '?', '!' -> changes += GitChange(row.substring(2), ".", row.substring(0, 1),
                    if (row[0] == '?') "untracked" else "ignored")
                '1', '2', 'u' -> {
                    val columns = row.split(' ', limit = when (row[0]) { '1' -> 9; '2' -> 10; else -> 11 })
                    val xy = columns[1]
                    changes += GitChange(columns.last(), xy.take(1), xy.drop(1), when (row[0]) {
                        '2' -> if (columns[8].startsWith('C')) "copied" else "renamed"
                        'u' -> "conflict"
                        else -> "tracked"
                    }, if (row[0] == '2') records.next() else null)
                }
                else -> gitError("GIT_REPOSITORY_INVALID", "Git returned an unrecognized status record.")
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes)
        if (root != null) for (change in changes) {
            if (change.worktree == "." || change.kind == "ignored") continue
            val resolved = File(root, change.path)
            runCatching {
                if (resolved.parentFile!!.canonicalFile != resolved.parentFile!!.absoluteFile) return@runCatching
                val attributes = Files.readAttributes(resolved.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                val identity = "${attributes.lastModifiedTime()}/${attributes.size()}/${attributes.fileKey()}"
                digest.update(identity.toByteArray())
                digest.update(0.toByte())
            }
        }
        token = digest.digest().joinToString("") { "%02x".format(it) }

    }

    fun wire(merging: Boolean, offset: Int, limit: Int, scope: String? = null, directory: Boolean = false): Map<String, Any?> {
        val visible = if (scope == null) changes else if (directory) changes.filter { it.path.startsWith("$scope/") }
            else changes.filter { it.path == scope || it.original == scope }
        return mapOf(
        "initialized" to true, "branch" to branch, "head" to head, "upstream" to upstream,
        "detached" to (branch == null && head != null), "ahead" to ahead, "behind" to behind,
        "dirty" to dirty, "token" to token, "count" to visible.size, "merging" to merging,
        "changes" to visible.drop(offset).take(limit).map(GitChange::wire),
        "nextOffset" to (offset + limit).takeIf { it < visible.size },
        )
    }
}
