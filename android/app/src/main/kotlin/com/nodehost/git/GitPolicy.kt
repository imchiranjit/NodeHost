package com.nodehost.git

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

internal object GitPolicy {
    private val safeSegment = Regex("[A-Za-z0-9._~-]{1,150}")
    private val safeRef = Regex("[A-Za-z0-9_][A-Za-z0-9_./-]{0,180}")
    private val oid = Regex("[0-9a-f]{40}([0-9a-f]{24})?")

    fun url(input: Any?): String {
        val raw = input as? String ?: ""
        val uri = runCatching { URI(raw) }.getOrNull()
        if (raw.length > 1024 || uri?.scheme != "https" || uri.host == null || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.port != -1 && uri.port !in 1..65535 ||
            uri.rawPath.removePrefix("/").split('/').any { it in listOf(".", "..") || !safeSegment.matches(it) }) {
            gitError("GIT_UNSUPPORTED_PROTOCOL", "Use a plain HTTPS repository URL without credentials, query parameters or fragments.")
        }
        val port = if (uri.port in listOf(-1, 443)) "" else ":${uri.port}"
        return "https://${uri.host.lowercase()}$port${uri.rawPath}"
    }

    fun ref(input: Any?): String {
        val value = input as? String ?: ""
        if (!safeRef.matches(value) || value == "HEAD" || value == "@" || ".." in value ||
            value.split('/').any { it.isEmpty() || it.startsWith('.') || it.endsWith(".lock") || it.endsWith('.') })
            gitError("GIT_BRANCH_NOT_FOUND", "Enter a valid Git branch or tag name.")
        return value
    }

    fun remote(input: Any?): String = ref(input).also {
        if ('/' in it || it.length > 64) gitError("GIT_REMOTE_INVALID", "Enter a simple remote name.")
    }

    fun revision(input: Any?): String {
        val value = input as? String ?: ""
        if (!oid.matches(value)) gitError("GIT_REVISION_INVALID", "Select a full commit identifier.")
        return value
    }

    fun path(value: Any?): String {
        if (value !is String || value.isEmpty() || value.toByteArray().size > 4096 || '\u0000' in value ||
            value.split('/').any { it in listOf("", ".", "..") || it.equals(".git", true) ||
                it.equals(".nodehost", true) || it.startsWith(".nh-") })
            gitError("GIT_PATH_INVALID", "Select a file inside the repository.")
        return value
    }

    fun sensitive(path: String): Boolean {
        val name = path.substringAfterLast('/').lowercase()
        return name == ".env" || name.startsWith(".env.") || name in setOf(".npmrc", ".netrc", "credentials.json",
            "id_rsa", "id_ed25519", ".git-credentials") || name.endsWith(".pem") || name.endsWith(".key") ||
            name.endsWith(".p12") || name.endsWith(".pfx")
    }

    fun root(root: File) {
        if (!root.isDirectory || root.canonicalFile != root.absoluteFile)
            gitError("GIT_REPOSITORY_INVALID", "Project source does not resolve to its managed directory.")
    }

    fun metadata(root: File): File? {
        root(root)
        val git = File(root, ".git")
        if (!Files.exists(git.toPath(), NOFOLLOW_LINKS)) return null
        if (!Files.isDirectory(git.toPath(), NOFOLLOW_LINKS))
            gitError("GIT_REPOSITORY_INVALID", "Managed operations require a project-local .git directory.")
        val unsupported = setOf("commondir", "gitdir", "config.worktree", "worktrees", "modules",
            "objects/info/alternates", "objects/info/http-alternates", "info/grafts")
        Files.walk(git.toPath()).use { paths ->
            val entries = paths.iterator()
            var count = 0
            while (entries.hasNext()) {
                val entry = entries.next()
                if (++count > 100_000) gitError("GIT_STORAGE_LIMIT", "Git metadata contains too many entries.")
                val attr = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                val relative = git.toPath().relativize(entry).toString()
                if ((!attr.isDirectory && !attr.isRegularFile) || relative in unsupported ||
                    relative.endsWith(".promisor") || attr.isRegularFile &&
                    android.system.Os.lstat(entry.toString()).st_nlink != 1L) {
                    gitError("GIT_REPOSITORY_INVALID", "Managed Git requires ordinary repository metadata without external links.")
                }
            }
        }
        val config = File(git, "config")
        if (!config.isFile || config.length() > 128 * 1024 || !File(git, "HEAD").isFile)
            gitError("GIT_REPOSITORY_INVALID", "Repository HEAD or configuration is missing or oversized.")
        return git
    }

    fun configuration(records: List<String>): Map<String, String> {
        val config = linkedMapOf<String, String>()
        for (record in records) {
            val key = record.substringBefore('\n')
            val value = record.substringAfter('\n', "")
            val supported = when (key) {
                "core.repositoryformatversion" -> value == "0"
                "core.filemode", "core.logallrefupdates", "core.ignorecase", "core.precomposeunicode" ->
                    value in listOf("true", "false")
                "core.bare" -> value == "false"
                "user.name", "user.email" -> value.length <= 256 && value.none(Char::isISOControl)
                else -> configSubsection(key, value)
            }
            if (!supported || config.put(key, value) != null)
                gitError("GIT_REPOSITORY_INVALID", "Repository configuration contains an unsupported or duplicate setting.")
        }
        return config
    }

    private fun configSubsection(key: String, value: String): Boolean {
        val name = key.substringAfter('.').substringBeforeLast('.')
        return when (key.substringBefore('.') to key.substringAfterLast('.')) {
            "remote" to "url" -> remote(name) == name && url(value) == value
            "remote" to "fetch" -> remote(name) == name &&
                value in setOf("+refs/heads/*:refs/remotes/$name/*") ||
                narrowFetch(name, value)
            "branch" to "remote" -> ref(name) == name && remote(value) == value
            "branch" to "merge" -> ref(name) == name && value.startsWith("refs/heads/") &&
                ref(value.removePrefix("refs/heads/")).isNotEmpty()
            else -> false
        }
    }

    private fun narrowFetch(name: String, value: String): Boolean {
        val prefix = "+refs/heads/"
        if (!value.startsWith(prefix)) return false
        val branch = value.removePrefix(prefix).substringBefore(':')
        return remote(name) == name && ref(branch) == branch &&
            value == "$prefix$branch:refs/remotes/$name/$branch"
    }
}
