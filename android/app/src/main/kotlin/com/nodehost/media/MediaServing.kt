package com.nodehost.media

import com.nodehost.RuntimeManager
import com.nodehost.files.ProjectPathResolver
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class MediaServing(private val runtime: RuntimeManager, private val files: MediaFiles) {
    private data class Session(val id: String, val process: Process, val scratch: File, val urls: Map<String, Any?>)
    private val reader = Executors.newSingleThreadExecutor()
    private var session: Session? = null

    @Synchronized
    fun start(id: String, root: File, entry: String, lan: Boolean, cors: String?): Map<String, Any?> {
        if (cors != null && !validOrigin(cors)) throw MediaFailure("MEDIA_INPUT_INVALID", "Enter a single HTTP or HTTPS origin.")
        stop()
        runtime.checkNode()
        val scratch = Files.createTempDirectory(files.directory("temporary").toPath(), "serve-").toFile()
        val script = File(scratch, "serve.cjs")
        var started: Process? = null
        try {
            runtime.media.copyServingScript(script)
            val token = UUID.randomUUID().toString().replace("-", "")
            val process = ProcessBuilder(runtime.launcher.path, "--controlled", "1200", runtime.node.path, script.path,
                root.path, token, if (lan) "0.0.0.0" else "127.0.0.1", cors.orEmpty())
                .directory(scratch).redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).apply {
                    environment().clear()
                }.start()
            started = process
            val port = reader.submit<Int?> {
                process.inputStream.bufferedReader().use { it.readLine()?.toIntOrNull() }
            }.get(6, TimeUnit.SECONDS)?.takeIf { it in 1024..65535 }
                ?: throw MediaFailure("MEDIA_OUTPUT_INVALID", "The local media server could not bind a port.")
            val encodedEntry = entry.split('/').joinToString("/") { android.net.Uri.encode(it) }
            val endpoint = "$port/$token/$encodedEntry"
            val lanUrls = if (lan) lanAddresses().map { "http://$it:$endpoint" } else emptyList()
            val urls = mapOf("active" to true, "jobId" to id, "lan" to lan, "url" to "http://127.0.0.1:$endpoint", "lanUrls" to lanUrls)
            session = Session(id, process, scratch, urls)
            return urls
        } catch (error: Exception) {
            started?.let(::stopProcess)
            ProjectPathResolver.deleteTree(scratch)
            if (error is MediaFailure) throw error
            throw MediaFailure("MEDIA_OUTPUT_INVALID", "The local media server could not start.")
        }
    }

    @Synchronized
    fun status(): Map<String, Any?> {
        val active = session
        if (active?.process?.isAlive != true) stop()
        return session?.urls ?: mapOf("active" to false)
    }

    @Synchronized
    fun serving(id: String): Boolean = session?.let { it.id == id && it.process.isAlive } == true

    @Synchronized
    fun active() = session?.process?.isAlive == true

    @Synchronized
    fun stop() {
        val active = session ?: return
        session = null
        stopProcess(active.process)
        ProjectPathResolver.deleteTree(active.scratch)
    }

    private fun stopProcess(process: Process) {
        runCatching {
            process.outputStream.close()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroy()
        }
    }

    private fun validOrigin(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null &&
            uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null
    }.getOrDefault(false)

    private fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
}
