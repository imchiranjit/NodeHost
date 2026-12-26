package com.nodehost

import org.json.JSONObject
import java.io.File

class LaunchConfig(private val source: File, private val config: JSONObject) {
    val directory: File = if (config.optString("workingDirectory", ".") == ".") source.canonicalFile
        else Importer.entry(source, config.getString("workingDirectory"))
    private val mode = config.optString("launchMode", "NODE_ENTRY")
    val usesNpm = mode == "NPM_SCRIPT"
    private val nodeArgs = arguments("nodeArguments")
    private val scriptArgs = arguments("scriptArguments")
    private val entry: File?
    private val script: String?

    init {
        require(directory.isDirectory) { "INVALID_CONFIG: Working directory does not exist" }
        require(nodeArgs.all { it.startsWith("--") && it.substringBefore('=') !in setOf(
            "--eval", "--print", "--check", "--test", "--run", "--version", "--help",
        ) }) { "INVALID_CONFIG: Use long Node flags, with = for option values" }
        when (mode) {
            "NODE_ENTRY" -> {
                entry = Importer.entry(directory, config.optString("entryPoint", config.optString("entryPath")))
                require(entry.isFile) { "INVALID_CONFIG: Entry file is missing" }
                script = null
            }
            "NPM_SCRIPT" -> {
                require(config.optBoolean("trustedNpmScripts")) { "TRUST_REQUIRED: Confirm that this project can run npm scripts" }
                require(nodeArgs.isEmpty()) { "INVALID_CONFIG: Set Node flags inside the npm script" }
                script = config.optString("scriptName", "start")
                require(script.matches(Regex("[A-Za-z0-9][A-Za-z0-9:_-]{0,100}"))) { "INVALID_CONFIG: Invalid npm script name" }
                val command = scripts(directory).optString(script).trim()
                require(command.matches(nodeCommand)) {
                    "UNSUPPORTED_SCRIPT: Use a simple node command in package.json or select a Node entry point. Desktop commands, shell operators and executable shebangs are unsupported."
                }
                entry = null
            }
            else -> throw IllegalArgumentException("INVALID_CONFIG: Unknown launch mode")
        }
    }

    fun arguments(npm: () -> File): List<String> = if (usesNpm) {
        listOf(npm().absolutePath, "--ignore-scripts", "--script-shell=/system/bin/sh", "run",
            requireNotNull(script), "--") + scriptArgs
    } else nodeArgs + requireNotNull(entry).absolutePath + scriptArgs

    fun hasHeapOption() = if (usesNpm) hasHeapFlag(scripts(directory).optString(requireNotNull(script)))
        else nodeArgs.any(::hasHeapFlag)

    private fun arguments(key: String): List<String> {
        val array = config.optJSONArray(key) ?: return emptyList()
        require(array.length() <= 64) { "INVALID_CONFIG: Too many arguments" }
        return (0 until array.length()).map {
            val item = array.get(it)
            require(item is String && item.length <= 4096 && '\u0000' !in item) { "INVALID_CONFIG: Invalid argument" }
            item
        }
    }

    companion object {
        // Let npm handle shell quoting and argument forwarding for the supported command subset.
        private val nodeCommand = Regex("""node(?:\s+(?:[A-Za-z0-9_./:=@,+%-]+|'[^'\r\n]*'|"[A-Za-z0-9_ ./ :=@,+%-]*"))+""")

        fun hasHeapFlag(value: String): Boolean =
            Regex("""(?:^|[\s'"])--max[-_]old[-_]space[-_]size(?:[-_]percentage)?(?=$|[=\s'"])""").containsMatchIn(value)

        fun scripts(directory: File): JSONObject {
            val pkg = File(directory, "package.json")
            if (!pkg.isFile) return JSONObject()
            require(pkg.length() <= 1024 * 1024) { "INVALID_CONFIG: package.json exceeds 1 MiB" }
            return JSONObject(pkg.readText()).optJSONObject("scripts") ?: JSONObject()
        }
    }
}
