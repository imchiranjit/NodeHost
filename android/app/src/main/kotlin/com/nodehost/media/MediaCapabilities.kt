package com.nodehost.media

import java.io.File

internal class MediaCapabilities(private val runtime: MediaRuntime, private val executor: MediaExecutor, private val work: File) {
    private var cached: Map<String, Any?>? = null

    @Synchronized
    fun verified(): Map<String, Any?> {
        cached = null
        val failures = runtime.failures(recheck = true)
        return mapOf("ok" to (failures.isEmpty() && runtime.available), "failed" to failures)
    }

    @Synchronized
    fun read(): Map<String, Any?> {
        if (!runtime.available) return runtime.info()
        cached?.let { return it }
        check(work.mkdirs() || work.isDirectory)
        fun command(name: String, probe: Boolean = false): String {
            val result = executor.run(work, probe, listOf("-$name"), timeoutMs = 8000)
            if (result.exitCode != 0) throw MediaFailure("MEDIA_RUNTIME_INTEGRITY_FAILED", "The packaged runtime did not report its capabilities.", result.exitCode)
            return result.stdout
        }
        val encoders = named(command("encoders"), Regex("^\\s*[VAS][A-Z.]{5}\\s+(\\S+)"))
        val decoders = named(command("decoders"), Regex("^\\s*[VAS][A-Z.]{5}\\s+(\\S+)"))
        val formats = command("formats").lineSequence().mapNotNull {
            val match = Regex("^\\s*([D. ])([E. ])\\s+([a-zA-Z0-9_,]+)\\s").find(it) ?: return@mapNotNull null
            mapOf("name" to match.groupValues[3], "demux" to (match.groupValues[1] == "D"), "mux" to (match.groupValues[2] == "E"))
        }.toList()
        return (runtime.info() + mapOf(
            "ffmpegVersion" to command("version").lineSequence().firstOrNull(),
            "ffprobeVersion" to command("version", true).lineSequence().firstOrNull(),
            "buildConfiguration" to command("buildconf").trim().take(8192),
            "encoders" to encoders,
            "decoders" to decoders,
            "formats" to formats,
            "streamingMuxers" to formats.filter { it["mux"] == true && it["name"] in setOf("dash", "hls") }.map { it["name"] },
            "filters" to named(command("filters"), Regex("^\\s*[TSC.]{2,3}\\s+(\\S+)")),
            "protocols" to command("protocols").lineSequence().map { it.trim() }.filter { it.matches(Regex("[a-z0-9_]+")) }.distinct().toList(),
            "hardwareAccelerationIndicators" to command("hwaccels").lineSequence().map { it.trim() }.filter { it.matches(Regex("[a-z0-9_]+")) }.toList(),
            "hardwareAccelerationVerified" to false,
        )).also { cached = it }
    }

    private fun named(output: String, pattern: Regex) = output.lineSequence().mapNotNull {
        pattern.find(it)?.groupValues?.get(1)?.takeUnless { name -> name == "=" }
    }.toList()
}
