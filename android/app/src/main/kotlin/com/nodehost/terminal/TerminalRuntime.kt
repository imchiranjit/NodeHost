package com.nodehost.terminal

import android.content.Context
import com.nodehost.RuntimeManager
import com.nodehost.git.GitRuntime
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

internal enum class TerminalType { PROJECT_SHELL, GENERAL_SHELL, NODE_REPL, NPM_COMMAND, DIRECT_PROCESS }
internal enum class TerminalState { CREATING, STARTING, RUNNING, CLOSING, EXITED, FAILED }

internal class TerminalLaunchCancelled : IllegalStateException()

internal class TerminalRuntime(private val context: Context, private val runtime: RuntimeManager) {
    private val git = GitRuntime(context)
    private val native = File(context.applicationInfo.nativeLibraryDir)
    private val shell = File("/system/bin/sh")
    private val broker = File(native, "libnh_pty.so")
    private val npmCommand = File(native, "libnh_npm.so")
    private val manifest by lazy {
        JSONObject(context.assets.open("nodehost-terminal.json").bufferedReader().use { it.readText() })
            .getJSONObject("files")
    }
    private val verified by lazy {
        listOf(broker, npmCommand).all { file ->
            file.canExecute() && file.inputStream().use(RuntimeManager::hash) == manifest.getString("native/${file.name}")
        } && shell.canExecute()
    }

    fun info() = mapOf("available" to runCatching { verified }.getOrDefault(false),
        "shell" to shell.path, "git" to git.available, "term" to "xterm-256color", "abi" to android.os.Build.SUPPORTED_ABIS.first())

    fun start(session: TerminalSession, home: File, temp: File, profile: Map<String, String>,
              entry: String?, arguments: List<String>, projectEnvironment: Map<String, String>): Process {
        check(runCatching { verified }.getOrDefault(false)) { "PTY_RUNTIME_UNAVAILABLE: Reinstall a verified APK." }
        if (session.stopRequested) throw TerminalLaunchCancelled()
        val cli = runtime.npm()
        val userConfig = File(temp, "npmrc").apply { check(createNewFile()) }
        val bin = File(temp, "bin").apply { check(mkdir()) }
        Files.createSymbolicLink(File(bin, "node").toPath(), runtime.node.toPath())
        Files.createSymbolicLink(File(bin, "npm").toPath(), npmCommand.toPath())
        runtime.media.linkCommands(bin)
        val shellGit = session.type in setOf(TerminalType.PROJECT_SHELL, TerminalType.GENERAL_SHELL) && git.available
        if (shellGit) git.linkCommands(bin, localTransport = true)
        val command = when (session.type) {
            TerminalType.PROJECT_SHELL, TerminalType.GENERAL_SHELL -> listOf(shell.path, "-i")
            TerminalType.NODE_REPL -> listOf(runtime.node.path, "-i")
            TerminalType.NPM_COMMAND -> listOf(npmCommand.path) + arguments
            TerminalType.DIRECT_PROCESS -> listOf(runtime.node.path, requireNotNull(entry)) + arguments
        }
        val builder = ProcessBuilder(listOf(broker.path, session.columns.toString(), session.rows.toString()) + command)
            .directory(session.directory)
        builder.environment().apply {
            clear()
            putAll(projectEnvironment)
            putAll(profile.filterKeys { key ->
                key !in setOf("ENV", "BASH_ENV", "SHELLOPTS", "CDPATH", "HISTFILE", "NODE_REPL_HISTORY", "NODE_OPTIONS") &&
                    !key.startsWith("GIT_") && !key.startsWith("NODEHOST_") && !key.startsWith("NPM_CONFIG_", true) && !key.startsWith("LD_")
            })
            putAll(mapOf("HOME" to home.path, "PATH" to "${bin.path}:/system/bin", "TMPDIR" to temp.path,
                "TERM" to "xterm-256color", "COLORTERM" to "truecolor", "LANG" to "C.UTF-8",
                "COLUMNS" to session.columns.toString(), "LINES" to session.rows.toString(),
                "NODE_REPL_HISTORY" to "", "HISTFILE" to "/dev/null", "ENV" to "/dev/null",
                "NODEHOST_NODE" to runtime.node.path, "NODEHOST_NPM" to cli.path,
                "npm_config_cache" to File(home, "npm-cache").path,
                "npm_config_userconfig" to userConfig.path, "npm_config_globalconfig" to "/dev/null",
                "npm_config_strict_ssl" to "true", "npm_config_script_shell" to shell.path,
                "npm_config_ignore_scripts" to "true", "npm_config_logs_max" to "0",
                "npm_config_update_notifier" to "false", "npm_config_fetch_retries" to "1"))
            if (shellGit) {
                putAll(git.transportEnvironment(bin))
                put("GIT_ALLOW_PROTOCOL", "https:file")
            }
            putAll(runtime.media.environment())
            session.project?.let { put("NODEHOST_PROJECT_ID", it) }
        }
        if (session.stopRequested) throw TerminalLaunchCancelled()
        return builder.start()
    }
}
