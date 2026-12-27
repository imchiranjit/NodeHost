package com.nodehost.git

import android.content.Context
import android.os.Build
import com.nodehost.RuntimeManager
import java.io.File
import java.nio.file.Files
import org.json.JSONObject

internal class GitFailure(val code: String, message: String, val exit: Int? = null) : Exception(message)
internal fun gitError(code: String, message: String): Nothing = throw GitFailure(code, message)

internal class GitRuntime(private val context: Context) {
    private val native = File(context.applicationInfo.nativeLibraryDir)
    private val git = File(native, "libgit_exec.so")
    private val https = File(native, "libgit_remote_https.so")
    private val manifest by lazy {
        context.assets.open("nodehost-git.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONObject("files")
        }
    }
    private val caDirectory
        get() = buildList {
            if (Build.VERSION.SDK_INT >= 34) add("/apex/com.android.conscrypt/cacerts")
            add("/system/etc/security/cacerts")
        }.firstOrNull { File(it).list().orEmpty().isNotEmpty() }
    private val verified by lazy { runCatching { failures().isEmpty() }.getOrDefault(false) }
    val available get() = verified && caDirectory != null

    fun failures(): List<String> {
        if (!git.canExecute() || !https.canExecute()) return listOf("Packaged Git executables are missing.")
        if (!manifest.has("native/${git.name}") || !manifest.has("native/${https.name}") ||
            !manifest.has("asset/runtime/git/versions.txt")) return listOf("Git manifest is incomplete.")
        return manifest.keys().asSequence().filter { key ->
            runCatching {
                val input = if (key.startsWith("native/")) File(native, key.removePrefix("native/")).inputStream()
                    else context.assets.open(key.removePrefix("asset/"))
                input.use(RuntimeManager::hash) != manifest.getString(key)
            }.getOrDefault(true)
        }.toList()
    }

    fun info() = mapOf(
        "available" to available,
        "versions" to if (verified) context.assets.open("runtime/git/versions.txt").bufferedReader().use { it.readText() } else null,
        "transports" to if (available) listOf("HTTPS") else emptyList(),
        "terminalCli" to available,
    )

    fun executable(): File {
        if (!available) gitError("GIT_RUNTIME_UNAVAILABLE", "Install a verified NodeHost APK with Android Git and system CA certificates.")
        return git
    }

    fun linkCommands(bin: File, localTransport: Boolean = false) {
        executable()
        Files.createSymbolicLink(File(bin, "git").toPath(), git.toPath())
        Files.createSymbolicLink(File(bin, "git-remote-https").toPath(), https.toPath())
        if (localTransport) {
            Files.createSymbolicLink(File(bin, "git-upload-pack").toPath(), git.toPath())
            Files.createSymbolicLink(File(bin, "git-receive-pack").toPath(), git.toPath())
        }
    }

    fun transportEnvironment(bin: File) = mapOf(
        "GIT_EXEC_PATH" to bin.path,
        "GIT_SSL_CAPATH" to requireNotNull(caDirectory),
        "GIT_TEMPLATE_DIR" to "",
    )
}
