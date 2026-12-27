package com.nodehost.media

import android.os.SystemClock
import com.nodehost.RuntimeManager
import com.nodehost.monitoring.MonitoredProcess
import com.nodehost.monitoring.ProcessRole
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal class MediaControl {
    @Volatile var cancelled = false
        private set
    @Volatile var observed: MonitoredProcess? = null
    private var child: Process? = null

    @Synchronized
    fun attach(process: Process?) {
        child = process
        if (cancelled) stop()
    }

    @Synchronized
    fun cancel() {
        cancelled = true
        stop()
    }

    fun check() {
        if (cancelled) throw MediaFailure("MEDIA_JOB_CANCELLED", "The media job was cancelled.")
    }

    private fun stop() {
        runCatching { child?.outputStream?.close() }
    }
}

internal data class MediaResult(val exitCode: Int, val stdout: String, val stderr: String)

internal class MediaExecutor(private val runtime: RuntimeManager) {
    private val readers = Executors.newFixedThreadPool(4)
    private val generations = AtomicLong(System.currentTimeMillis() * 1000)

    fun run(
        directory: File,
        probe: Boolean,
        args: List<String>,
        control: MediaControl = MediaControl(),
        timeoutMs: Long = 20_000,
        shutdownMs: Int = 1500,
        job: String? = null,
        project: String? = null,
        streaming: Boolean = false,
        guard: () -> Unit = {},
        progress: ((String) -> Unit)? = null,
    ): MediaResult {
        control.check()
        guard()
        require(directory.isDirectory && directory.canonicalFile == directory.absoluteFile)
        runtime.checkNode()
        val executable = runtime.media.executable(probe)
        val process = ProcessBuilder(
            listOf(runtime.launcher.path, "--controlled", shutdownMs.toString(), executable.path) + args,
        ).directory(directory).apply {
            environment().apply {
                clear()
                put("HOME", directory.path)
                put("TMPDIR", directory.path)
                put("PATH", "/system/bin")
                put("LANG", "C.UTF-8")
                put("LC_ALL", "C.UTF-8")
                put("AV_LOG_FORCE_NOCOLOR", "1")
                if (job != null) put("NODEHOST_REPORT_LAUNCHER_PID", "1")
            }
        }.start()
        val started = SystemClock.elapsedRealtime()
        val role = when {
            probe -> ProcessRole.FFPROBE_JOB
            streaming -> ProcessRole.MEDIA_STREAMING
            else -> ProcessRole.FFMPEG_JOB
        }
        val observed = job?.let { MonitoredProcess(project ?: "media", generations.incrementAndGet(), role, process, started, job) }
        try {
            control.observed = observed
            control.attach(process)
            val out = readers.submit<Capture> { collect(process.inputStream, if (progress == null) 1_048_576 else 0, progress) }
            val err = readers.submit<Capture> {
                var records = 0
                collect(process.errorStream, 24_576) { line ->
                    if (records++ < 2) observed?.accept(line)
                }
            }
            var nextCheck = started + 500
            while (!process.waitFor(150, TimeUnit.MILLISECONDS)) {
                control.check()
                val now = SystemClock.elapsedRealtime()
                if (now - started >= timeoutMs) throw MediaFailure("MEDIA_JOB_TIMEOUT", "The media command exceeded its time limit.")
                if (now >= nextCheck) {
                    guard()
                    nextCheck = now + 500
                }
            }
            control.check()
            guard()
            val stdout = out.get(3, TimeUnit.SECONDS)
            val stderr = err.get(3, TimeUnit.SECONDS)
            if (progress == null && stdout.truncated)
                throw MediaFailure("MEDIA_OUTPUT_INVALID", "The command exceeded the metadata output limit.")
            return MediaResult(process.exitValue(), stdout.text, stderr.text)
        } finally {
            process.outputStream.close()
            // Closing the launcher's control pipe terminates and reaps its process group.
            if (!process.waitFor(shutdownMs + 2000L, TimeUnit.MILLISECONDS)) {
                process.destroy()
                process.waitFor(shutdownMs + 1000L, TimeUnit.MILLISECONDS)
            }
            control.attach(null)
            control.observed = null
        }
    }

    private data class Capture(val text: String, val truncated: Boolean)

    private fun collect(stream: InputStream, cap: Int, lineReceived: ((String) -> Unit)? = null): Capture = stream.use {
        val bytes = ByteArrayOutputStream()
        val line = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var truncated = false
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            val keep = minOf(count, cap - bytes.size())
            bytes.write(buffer, 0, keep)
            truncated = truncated || count != keep
            if (lineReceived == null) continue
            for (index in 0 until count) {
                val byte = buffer[index].toInt() and 255
                if (byte == 10) {
                    lineReceived(line.toString(Charsets.UTF_8.name()).trimEnd('\r'))
                    line.reset()
                } else if (line.size() < 512) line.write(byte)
            }
        }
        Capture(bytes.toString(Charsets.UTF_8.name()), truncated)
    }
}
