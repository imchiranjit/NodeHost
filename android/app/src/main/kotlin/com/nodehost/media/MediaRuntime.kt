package com.nodehost.media

import android.content.Context
import com.nodehost.RuntimeManager
import com.nodehost.toMap
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

internal class MediaFailure(val code: String, message: String, val exitCode: Int? = null) : Exception(message)

internal class MediaRuntime(private val context: Context) {
    private val native = File(context.applicationInfo.nativeLibraryDir)
    val ffmpeg = File(native, "libffmpeg_exec.so")
    val ffprobe = File(native, "libffprobe_exec.so")
    private val programs = mapOf("ffmpeg" to ffmpeg, "ffprobe" to ffprobe)
    private val manifest by lazy {
        context.assets.open("nodehost-media.json").bufferedReader().use { reader ->
            JSONObject(reader.readText()).also { check(it.getInt("format") == 1) }.getJSONObject("files")
        }
    }
    private val declared = "asset/runtime/media/manifest.json"
    private var checked: List<String>? = null

    val installed get() = programs.values.any(File::exists)

    @Synchronized
    fun failures(recheck: Boolean = false): List<String> {
        if (!recheck) checked?.let { return it }
        return runCatching {
            val missing = (programs.values.map { "native/${it.name}" } + declared).filterNot(manifest::has)
            val mismatches = manifest.keys().asSequence().filter { key ->
                runCatching {
                    val input = when {
                        programs.values.any { "native/${it.name}" == key } -> {
                            val file = File(native, key.removePrefix("native/"))
                            check(file.canExecute())
                            file.inputStream()
                        }
                        key.startsWith("asset/runtime/media/") -> context.assets.open(key.removePrefix("asset/"))
                        else -> error("Unknown media integrity entry")
                    }
                    input.use(RuntimeManager::hash) != manifest.getString(key)
                }.getOrDefault(true)
            }.toList()
            (missing + mismatches).distinct()
        }.getOrDefault(listOf("Media integrity manifest")).also { checked = it }
    }

    val available get() = installed && failures().isEmpty()

    fun info(): Map<String, Any?> = mapOf(
        "available" to available,
        "integrity" to if (available) "VERIFIED" else if (installed) "FAILED" else "MISSING",
        "build" to if (available) context.assets.open(declared.removePrefix("asset/")).bufferedReader().use {
            JSONObject(it.readText()).toMap()
        } else null,
    )

    fun executable(probe: Boolean): File {
        val file = if (probe) ffprobe else ffmpeg
        if (!file.canExecute()) throw MediaFailure(
            if (probe) "FFPROBE_RUNTIME_UNAVAILABLE" else "FFMPEG_RUNTIME_UNAVAILABLE",
            "Install a NodeHost APK with the packaged Android media runtime.",
        )
        if (!available) throw MediaFailure("MEDIA_RUNTIME_INTEGRITY_FAILED", "Reinstall a verified NodeHost APK in place.")
        return file
    }

    /** Command names are symlinks to the APK-extracted executables. */
    fun linkCommands(bin: File) {
        check(bin.canonicalFile == bin.absoluteFile && bin.isDirectory)
        if (!available) return
        programs.forEach { (name, program) ->
            val path = File(bin, name).toPath()
            if (!Files.isSymbolicLink(path) || Files.readSymbolicLink(path) != program.toPath()) {
                Files.deleteIfExists(path)
                Files.createSymbolicLink(path, program.toPath())
            }
        }
    }

    fun environment(): Map<String, String> = if (available) mapOf(
        "FFMPEG_PATH" to ffmpeg.path,
        "FFPROBE_PATH" to ffprobe.path,
    ) else emptyMap()

    fun copyServingScript(target: File) {
        executable(probe = false)
        val asset = "runtime/media/serve.cjs"
        context.assets.open(asset).use { source -> target.outputStream().use { source.copyTo(it) } }
        check(target.inputStream().use(RuntimeManager::hash) == manifest.getString("asset/$asset"))
    }
}
