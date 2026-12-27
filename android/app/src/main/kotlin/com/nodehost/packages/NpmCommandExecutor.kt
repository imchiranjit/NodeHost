package com.nodehost.packages

import android.content.Context
import android.system.Os
import com.nodehost.RuntimeManager
import com.nodehost.monitoring.MonitoredProcess
import com.nodehost.files.ProjectPathResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class NpmCancellation {
    private val cancelled = AtomicBoolean()
    @Volatile private var process: Process? = null
    fun isCancelled() = cancelled.get()
    fun cancel() {
        cancelled.set(true)
        process?.let { runCatching { it.outputStream.close() } }
    }
    fun attach(child: Process?) {
        process = child
        if (isCancelled()) child?.outputStream?.close()
    }
    fun check() {
        if (isCancelled()) packageError("PACKAGE_OPERATION_CANCELLED", "The package operation was cancelled.")
    }
}

internal data class NpmResult(val exit: Int, val out: String, val err: String, val truncated: Boolean) {
    fun json(): JSONObject? = if (truncated) null else runCatching { JSONObject(out) }.getOrNull()
    fun assertSuccess() {
        if (exit == 0) return
        val diagnostics = out + "\n" + err
        val reason = when {
            "ENOTCACHED" in diagnostics -> "PACKAGE_CACHE_MISS" to "Required package data is missing from this project's cache."
            "EBADENGINE" in diagnostics -> "PACKAGE_ENGINE_MISMATCH" to "A package requires a different Node.js version."
            "EBADPLATFORM" in diagnostics -> "PACKAGE_NATIVE_COMPATIBILITY_ERROR" to "A package does not support Android ARM64."
            "ERESOLVE" in diagnostics || "EOVERRIDE" in diagnostics -> "PACKAGE_DEPENDENCY_CONFLICT" to "Review peer requirements and dependency ranges before retrying."
            "E401" in diagnostics || "ENEEDAUTH" in diagnostics -> "REGISTRY_AUTH_REQUIRED" to "This registry requires a valid project token."
            "E403" in diagnostics -> "REGISTRY_AUTH_FAILED" to "The registry denied this request."
            "E404" in diagnostics || "ETARGET" in diagnostics -> "PACKAGE_NOT_FOUND" to "The package or requested version was not found at the configured registry."
            "ENODEHOSTSPEC" in diagnostics || "PACKAGE_SPEC_INVALID" in diagnostics -> "PACKAGE_SPEC_INVALID" to "Only registry packages and valid npm versions are supported."
            "ENODEHOSTREGISTRY" in diagnostics || "ENOTFOUND" in diagnostics || "ECONN" in diagnostics ||
                "CERT_" in diagnostics -> "REGISTRY_UNREACHABLE" to "Check the configured HTTPS registry, network and device trust."
            else -> "PACKAGE_INSTALL_FAILED" to "npm exited with code $exit. Review the operation logs."
        }
        packageError(reason.first, reason.second)
    }
}

internal class NpmCommandExecutor(
    private val context: Context, private val runtime: RuntimeManager, base: File,
) {
    private val sessions = File(base, "npm-sessions")
    private val readers = Executors.newCachedThreadPool()

    init {
        // A process death also ends managed launchers. Remove any abandoned private config files.
        ProjectPathResolver.deleteTree(sessions)
        check(sessions.mkdirs())
        Os.chmod(sessions.path, 448)
    }

    fun cache(folder: File) = File(folder, "home/npm-cache").also {
        if (it.canonicalFile != it.absoluteFile)
            packageError("PACKAGE_CACHE_UNAVAILABLE", "The npm cache path is not contained in project storage.")
    }

    fun run(
        root: File, folder: File, routes: List<RegistryRoute>, args: List<String>,
        cancellation: NpmCancellation = NpmCancellation(), network: NetworkMode = NetworkMode.ONLINE,
        timeout: Long = 60, scripts: Boolean = false, json: Boolean = true,
        audit: Boolean = false, onLog: ((String, String) -> Unit)? = null,
        inspect: JSONObject? = null, exit: (Int) -> Unit = {},
        observe: ((Process?) -> MonitoredProcess?)? = null,
    ): NpmResult {
        cancellation.check()
        if (scripts && !File("/system/bin/sh").canExecute())
            packageError("PACKAGE_NATIVE_COMPATIBILITY_ERROR", "Android's system shell is unavailable for lifecycle scripts.")
        val cli = runtime.npm()
        val work = Files.createTempDirectory(sessions.toPath(), "npm-").toFile()
        try {
            Os.chmod(work.path, 448)
            val runner = File(work, "runner.cjs")
            context.assets.open("package-manager/npm-runner.cjs").use { input ->
                runner.outputStream().use { input.copyTo(it) }
            }
            val rc = privateFile(work, "config")
            val policyFile = privateFile(work, "policy")
            val credentials = if (inspect == null && network != NetworkMode.OFFLINE)
                routes.mapNotNull { route -> route.token()?.let { route to it } } else emptyList()
            if (scripts && credentials.isNotEmpty())
                packageError("TRUST_REQUIRED", "Disable lifecycle scripts for operations using private registry tokens.")
            val policy = JSONObject()
                .put("routes", JSONArray(routes.map { mapOf("url" to it.endpoint.url, "scope" to it.scope) })).put("offline", network == NetworkMode.OFFLINE)
                .put("credentials", JSONArray(credentials.sortedByDescending { it.first.endpoint.url.length }.map { (route, token) ->
                    JSONObject().put("url", route.endpoint.url).put("scope", route.scope).put("token", token)
                })).put("input", inspect)
            policyFile.writeText(policy.toString())
            val default = routes.firstOrNull { it.scope.isEmpty() }?.endpoint?.url ?: RegistryUrl.PUBLIC
            rc.writeText(routes.filter { it.scope.isNotEmpty() }.joinToString("\n") { "${it.scope}:registry=${it.endpoint.url}" })
            val cache = cache(folder)
            val directory = if (inspect != null || args.firstOrNull() == "cache") work else root
            val argv = mutableListOf(runtime.launcher.path, "--controlled", "2000", runtime.node.path,
                runner.path, cli.path, policyFile.path, if (inspect == null) "npm" else "inspect")
            if (inspect == null) {
                argv += listOf("--userconfig=${rc.path}", "--globalconfig=/dev/null", "--prefix=${directory.path}",
                    "--registry=$default", "--cache=${cache.path}", "--strict-ssl=true",
                    "--ignore-scripts=${!scripts}", "--script-shell=/system/bin/sh", "--include=dev",
                    "--loglevel=notice", "--logs-max=0", "--no-update-notifier", "--no-fund", "--progress=false",
                    "--fetch-retries=1", "--fetch-timeout=20000", "--audit=$audit")
                if (args.firstOrNull() != "outdated") argv += "--workspaces=false"
                if (json) argv += "--json"
                network.flag?.let { argv += it }
                argv += args
            }
            val bin = File(work, "bin").apply { mkdir() }
            Files.createSymbolicLink(File(bin, "node").toPath(), runtime.node.toPath())
            runtime.media.linkCommands(bin)
            val temp = File(work, "tmp").apply { mkdir() }
            val builder = ProcessBuilder(argv).directory(directory)
            builder.environment().apply {
                clear()
                put("PATH", "${bin.path}:/system/bin")
                putAll(runtime.media.environment())
                put("HOME", work.path)
                put("TMPDIR", temp.path)
                put("GIT_CONFIG_NOSYSTEM", "1")
                put("GIT_CONFIG_GLOBAL", "/dev/null")
                if (observe != null) put("NODEHOST_REPORT_LAUNCHER_PID", "1")
            }
            cancellation.check()
            val child = builder.start()
            val secrets = credentials.map { it.second }.distinct().sortedByDescending(String::length)
            try {
                cancellation.attach(child)
                val monitored = observe?.invoke(child)
                val stdout = readers.submit<Capture> { capture(child.inputStream, 12 * 1024 * 1024, secrets,
                    if (!json && onLog != null) { line -> onLog("npm.stdout", line) } else null) }
                val stderr = readers.submit<Capture> { capture(child.errorStream, 256 * 1024, secrets,
                    onLog?.let { log -> { line -> log("npm.stderr", line) } }, monitored?.let { it::accept }) }
                if (!child.waitFor(timeout, TimeUnit.SECONDS)) {
                    child.outputStream.close()
                    child.waitFor()
                    exit(child.exitValue())
                    cancellation.check()
                    packageError("PACKAGE_OPERATION_TIMEOUT", "npm exceeded the operation timeout.")
                }
                exit(child.exitValue())
                val out = stdout.get(5, TimeUnit.SECONDS)
                val err = stderr.get(5, TimeUnit.SECONDS)
                cancellation.check()
                return NpmResult(child.exitValue(), out.text, err.text, out.truncated)
            } finally {
                child.outputStream.close()
                if (child.isAlive) child.waitFor()
                cancellation.attach(null)
                observe?.invoke(null)
            }
        } finally {
            ProjectPathResolver.deleteTree(work)
        }
    }

    private fun privateFile(folder: File, name: String) = File(folder, name).also {
        check(it.createNewFile())
        Os.chmod(it.path, 384)
    }

    private data class Capture(val text: String, val truncated: Boolean)
    private fun capture(stream: InputStream, cap: Int, secrets: List<String>, log: ((String) -> Unit)?,
                        consume: ((String) -> Boolean)? = null): Capture =
        stream.bufferedReader().use { source ->
            val text = StringBuilder()
            val line = StringBuilder()
            val buffer = CharArray(4096)
            var truncated = false
            fun publish() {
                if (line.isNotEmpty() && consume?.invoke(line.toString()) != true) log?.invoke(if (line.length > 4096) "[Oversized npm line omitted]"
                    else redact(line.toString(), secrets))
                line.setLength(0)
            }
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                val remaining = cap - text.length
                text.append(buffer, 0, minOf(read, remaining))
                if (read > remaining) truncated = true
                if (log == null && consume == null) continue
                for (i in 0 until read) {
                    if (buffer[i] == '\n') publish() else if (line.length <= 4096) line.append(buffer[i])
                }
            }
            publish()
            Capture(redact(text.toString(), secrets), truncated)
        }

    companion object {
        private val urlCredentials = Regex("(?i)(https?://)[^/\\s@]+@")
        private val querySecrets = Regex("(?i)([?&](?:token|auth|access_token|password|key)=)[^&\\s]+")
        fun redact(text: String, secrets: List<String>): String {
            var safe = text.replace(urlCredentials, "$1[REDACTED]@").replace(querySecrets, "$1[REDACTED]")
            for (secret in secrets) safe = safe.replace(secret, "[REDACTED]")
            return safe
        }
    }
}
