package com.nodehost.git

import android.os.SystemClock
import com.nodehost.files.ProjectPathResolver
import com.nodehost.monitoring.MonitoredProcess
import com.nodehost.monitoring.ProcessRole
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal class GitJobControl {
    @Volatile var cancelled = false
        private set
    @Volatile var observed: MonitoredProcess? = null
    private var process: Process? = null

    @Synchronized fun attach(value: Process?) {
        process = value
        if (cancelled) stop()
    }

    @Synchronized fun cancel() {
        cancelled = true
        stop()
    }

    private fun stop() {
        runCatching { process?.outputStream?.close() }
    }

    fun check() {
        if (cancelled) gitError("GIT_OPERATION_CANCELLED", "Git operation cancelled.")
    }
}

internal data class GitResult(val exit: Int, val out: ByteArray, val err: String, val truncated: Boolean) {
    fun require(vararg accepted: Int): GitResult {
        if (exit == 0 || exit in accepted) return this
        val category = err.lowercase()
        val (code, message) = when {
            "returned error: 429" in category || "rate limit" in category ->
                "GIT_REMOTE_RATE_LIMITED" to "The remote is rate limiting requests. Wait before trying again."
            "authentication failed" in category || "returned error: 401" in category || "returned error: 403" in category ->
                "GIT_AUTH_FAILED" to "Check the repository credentials and permissions."
            "could not read username" in category || "terminal prompts disabled" in category ->
                "GIT_AUTH_REQUIRED" to "This repository may require scoped HTTPS credentials."
            "certificate" in category || "ssl" in category || "mbedtls" in category ->
                "GIT_TLS_ERROR" to "The remote HTTPS certificate or TLS connection could not be verified."
            "non-fast-forward" in category || "not possible to fast-forward" in category || "fetch first" in category ->
                "GIT_NON_FAST_FORWARD" to "Local and remote history need review before synchronizing."
            "resolve host" in category || "connect" in category || "timed out" in category ||
                "returned error" in category || "not found" in category && "repository" in category ->
                "GIT_REMOTE_UNREACHABLE" to "Check the repository address and network connection."
            "would be overwritten" in category || "local changes" in category ->
                "GIT_WORKTREE_DIRTY" to "Commit or stash the affected changes first."
            "not fully merged" in category ->
                "GIT_BRANCH_UNMERGED" to "Merge the branch before deleting it."
            "cannot lock ref" in category || "index.lock" in category ->
                "GIT_OPERATION_BUSY" to "Wait for the other Git process to finish and refresh."
            "not a valid object name" in category || "invalid reference" in category ||
                "remote branch" in category || "pathspec" in category && "did not match" in category ->
                "GIT_BRANCH_NOT_FOUND" to "The selected reference or path is no longer available."
            else -> "GIT_OPERATION_FAILED" to "Git exited with status $exit. Refresh repository status before retrying."
        }
        throw GitFailure(code, message, exit)
    }

    fun records(): List<String> {
        if (truncated) gitError("GIT_OUTPUT_LIMIT", "The repository result exceeds NodeHost’s output limit.")
        return out.gitRecords()
    }

    fun text() = out.toString(Charsets.UTF_8)
}

internal class GitExecutor(private val runtime: GitRuntime, private val launcher: File, private val scratch: File) {
    private val readers = Executors.newFixedThreadPool(8)
    private val generations = AtomicLong(System.currentTimeMillis() * 1000)

    fun run(directory: File, args: List<String>, control: GitJobControl, project: String? = null, jobId: String? = null,
            timeout: Long = 15, cap: Int = 2 * 1024 * 1024, extra: Map<String, String> = emptyMap(),
            storage: File? = null, progress: ((String) -> Unit)? = null): GitResult {
        control.check()
        if (args.isEmpty() || args.sumOf { it.toByteArray().size + 1 } > 100_000 || args.any { '\u0000' in it })
            gitError("GIT_ARGUMENT_INVALID", "Select fewer paths for this operation.")
        GitPolicy.root(directory)
        val executable = runtime.executable()
        check(scratch.mkdirs() || scratch.isDirectory)
        val work = Files.createTempDirectory(scratch.toPath(), "git-").toFile()
        try {
            val bin = File(work, "bin").apply { check(mkdir()) }
            val hooks = File(work, "hooks").apply { check(mkdir()) }
            runtime.linkCommands(bin)
            val builder = ProcessBuilder(listOf(launcher.path, "--controlled", "1500", executable.path,
                "--no-pager", "--literal-pathspecs") + args).directory(directory)
            builder.environment().apply {
                clear()
                putAll(runtime.transportEnvironment(bin))
                putAll(mapOf("HOME" to work.path, "TMPDIR" to work.path, "LANG" to "C.UTF-8", "LC_ALL" to "C.UTF-8",
                    "PATH" to "${bin.path}:/system/bin", "GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to "/dev/null",
                    "GIT_ATTR_NOSYSTEM" to "1", "GIT_TERMINAL_PROMPT" to "0", "GIT_ALLOW_PROTOCOL" to "https",
                    "GIT_CEILING_DIRECTORIES" to directory.parentFile!!.path))
                val settings = linkedMapOf(
                    "core.hooksPath" to hooks.path, "core.fsmonitor" to "false",
                    "core.attributesFile" to "/dev/null", "core.excludesFile" to "/dev/null",
                    "core.protectHFS" to "true", "core.protectNTFS" to "true", "credential.helper" to "",
                    "http.sslVerify" to "true", "http.followRedirects" to "false", "http.lowSpeedLimit" to "256",
                    "http.lowSpeedTime" to "30", "http.maxRetries" to "0", "submodule.recurse" to "false", "fetch.recurseSubmodules" to "false",
                    "maintenance.auto" to "false", "gc.auto" to "0", "commit.gpgSign" to "false",
                    "fetch.unpackLimit" to "1", "protocol.file.allow" to "never",
                ) + extra
                put("GIT_CONFIG_COUNT", settings.size.toString())
                settings.entries.forEachIndexed { index, setting ->
                    put("GIT_CONFIG_KEY_$index", setting.key)
                    put("GIT_CONFIG_VALUE_$index", setting.value)
                }
                if (project != null) put("NODEHOST_REPORT_LAUNCHER_PID", "1")
            }
            control.check()
            val process = builder.start()
            try {
                control.attach(process)
                val observed = project?.let {
                    MonitoredProcess(it, generations.incrementAndGet(), ProcessRole.GIT_OPERATION,
                        process, SystemClock.elapsedRealtime(), jobId)
                }
                control.observed = observed
                val out = readers.submit<Captured> { capture(process.inputStream, cap) }
                val err = readers.submit<Captured> { diagnostics(process.errorStream, observed, progress) }
                val expire = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeout)
                var nextStorage = 0L
                while (!process.waitFor(200L, TimeUnit.MILLISECONDS)) {
                    control.check()
                    val now = SystemClock.elapsedRealtime()
                    if (now >= expire) gitError("GIT_OPERATION_TIMEOUT", "Git exceeded the operation timeout.")
                    if (storage != null && now >= nextStorage) {
                        checkStorage(storage)
                        nextStorage = now + 1_000
                    }
                }
                control.check()
                storage?.let(::checkStorage)
                val stdout = out.get(4, TimeUnit.SECONDS)
                val stderr = err.get(4, TimeUnit.SECONDS)
                return GitResult(process.exitValue(), stdout.bytes, stderr.bytes.toString(Charsets.UTF_8), stdout.truncated)
            } finally {
                process.outputStream.close()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroy()
                    process.waitFor(3, TimeUnit.SECONDS)
                }
                control.attach(null)
                control.observed = null
            }
        } finally {
            ProjectPathResolver.deleteTree(work)
        }
    }

    private data class Captured(val bytes: ByteArray, val truncated: Boolean)

    private fun capture(stream: InputStream, cap: Int): Captured = stream.use {
        val retained = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var truncated = false
        while (true) {
            val size = it.read(buffer)
            if (size == -1) break
            val keep = minOf(size, cap - retained.size())
            retained.write(buffer, 0, keep)
            truncated = truncated || keep != size
        }
        Captured(retained.toByteArray(), truncated)
    }

    private fun diagnostics(stream: InputStream, observed: MonitoredProcess?, progress: ((String) -> Unit)?): Captured {
        // Identify launcher records before draining the bounded diagnostic data.
        val input = stream.buffered()
        if (observed != null) repeat(2) {
            val line = ByteArrayOutputStream()
            while (line.size() < 128) {
                val byte = input.read()
                if (byte == -1 || byte == '\n'.code) break
                line.write(byte)
            }
            observed.accept(line.toString(Charsets.UTF_8.name()))
        }
        if (progress == null) return capture(input, 48 * 1024)
        return input.use {
            val retained = ByteArrayOutputStream()
            val line = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            var next = 0L
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                retained.write(buffer, 0, minOf(count, 48 * 1024 - retained.size()))
                for (index in 0 until count) {
                    val byte = buffer[index]
                    if (byte == 10.toByte() || byte == 13.toByte()) {
                        val value = line.toString(Charsets.UTF_8.name())
                        val now = SystemClock.elapsedRealtime()
                        val matched = PROGRESS.find(value)
                        if (now >= next && matched != null) {
                            progress(matched.value)
                            next = now + 350
                        }
                        line.reset()
                    } else if (line.size() < 192) line.write(byte.toInt())
                }
            }
            Captured(retained.toByteArray(), false)
        }
    }

    companion object {
        private val PROGRESS = Regex("^(Receiving objects|Resolving deltas|Updating files|Counting objects):\\s+[0-9]{1,3}% \\([0-9]+/[0-9]+\\)")

        fun checkStorage(root: File) {
            val directory = if (root.isDirectory) root else root.parentFile!!
            if (directory.usableSpace < 192L * 1024 * 1024)
                gitError("GIT_STORAGE_LIMIT", "Keep at least 192 MiB of free app storage for Git operations.")
            if (!root.exists()) return
            var bytes = 0L
            var entries = 0
            Files.walk(root.toPath()).use { paths ->
                val files = paths.iterator()
                while (files.hasNext()) {
                    val file = files.next()
                    if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        bytes += runCatching { Files.size(file) }.getOrDefault(0)
                    if (bytes > 512L * 1024 * 1024 || ++entries > 50_000)
                        gitError("GIT_STORAGE_LIMIT", "Managed clone and fetch are limited to 512 MiB and 50,000 entries.")
                }
            }
        }
    }
}

internal fun InputStream.readGitBytes(limit: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16_384)
    while (result.size() < limit) {
        val count = read(buffer, 0, minOf(buffer.size, limit - result.size()))
        if (count < 0) break
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
}
