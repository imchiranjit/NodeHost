package com.nodehost.terminal

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class TerminalPreferences(context: Context, val directory: File) {
    private val prefs = context.getSharedPreferences("terminal", Context.MODE_PRIVATE)
    private val defaults = mapOf(
        "fontFamily" to "monospace", "fontSize" to 14, "lineHeight" to 115,
        "cursorStyle" to "block", "cursorBlink" to false, "theme" to "system",
        "scrollbackLines" to 2000, "outputKiB" to 512, "persistOutput" to false,
        "restoreLast" to true, "toolbar" to true, "copyOnSelection" to false,
        "confirmPaste" to true, "defaultType" to "GENERAL_SHELL", "defaultShell" to "/system/bin/sh",
        "historyMode" to "off", "historyLimit" to 50, "maxSessions" to 3, "keepInBackground" to false,
    )

    fun settings(): Map<String, Any> {
        val data = objectValue("settings")
        return defaults.mapValues { (key, value) -> data.opt(key) ?: value }
    }

    fun update(args: Map<*, *>): Map<String, Any> {
        val next = settings().toMutableMap()
        for ((key, value) in args) {
            val options = when (key) {
                "fontFamily" -> setOf("monospace", "sans-serif-monospace")
                "cursorStyle" -> setOf("block", "bar", "underline")
                "theme" -> setOf("system", "dark", "light")
                "defaultType" -> setOf("GENERAL_SHELL", "PROJECT_SHELL", "NODE_REPL")
                "defaultShell" -> setOf("/system/bin/sh")
                "historyMode" -> setOf("off", "session", "project")
                else -> emptySet()
            }
            val bounds = when (key) {
                "fontSize" -> 9..28
                "lineHeight" -> 100..170
                "scrollbackLines" -> 200..6000
                "outputKiB" -> 64..2048
                "historyLimit" -> 10..100
                "maxSessions" -> 1..6
                else -> null
            }
            require(key is String && value != null && when {
                options.isNotEmpty() -> value in options
                bounds != null -> value is Int && value in bounds
                else -> defaults[key] is Boolean && value is Boolean
            }) { "INVALID_ARGUMENT: Invalid terminal preference." }
            next[key] = value
        }
        prefs.edit().putString("settings", JSONObject(next).toString()).apply()
        if (next["persistOutput"] == false && directory.canonicalFile == directory.absoluteFile) {
            directory.listFiles().orEmpty().filter { transcript.matches(it.name) }.forEach { it.delete() }
        }
        if (next["historyMode"] != "project") prefs.edit().remove("history").apply()
        return next
    }

    fun recent(): JSONArray = runCatching { JSONArray(prefs.getString("recent", "[]")) }.getOrDefault(JSONArray())
    fun saveRecent(sessions: List<Map<String, Any?>>) {
        val fields = setOf("sessionId", "generation", "sessionType", "projectId", "title", "workingDirectory",
            "columns", "rows", "startedAt", "state", "exitCode", "error")
        prefs.edit().putString("recent", JSONArray(sessions.map { it.filterKeys(fields::contains) }).toString()).apply()
    }

    fun last() = prefs.getString("last", null)
    fun viewed(id: String?) { prefs.edit().putString("last", id).apply() }

    fun projectHistory(project: String): List<String> {
        val data = objectValue("history").optJSONArray(project) ?: return emptyList()
        return (0 until data.length()).map { data.getString(it) }
    }

    fun saveHistory(project: String, commands: List<String>) {
        val data = objectValue("history")
        if (commands.isEmpty()) data.remove(project) else data.put(project, JSONArray(commands))
        while (data.length() > 10) data.remove(data.keys().asSequence().first { it != project })
        prefs.edit().putString("history", data.toString()).apply()
    }

    private val transcript = Regex("[0-9a-f-]{36}\\.(bin|tmp)")

    private fun objectValue(key: String) = runCatching { JSONObject(prefs.getString(key, "{}")!!) }.getOrDefault(JSONObject())
}
