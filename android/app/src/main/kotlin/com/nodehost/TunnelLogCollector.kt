package com.nodehost

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

class TunnelLogCollector {
    @Synchronized
    fun append(dir: File, line: String) {
        if (!dir.isDirectory) return
        runCatching {
            val file = File(dir, "connector.log")
            if (file.length() > 512 * 1024) {
                val previous = File(dir, "previous.log")
                previous.delete()
                if (!file.renameTo(previous)) return
            }
            file.appendText("${System.currentTimeMillis()} $line\n")
        }
    }

    @Synchronized
    fun read(dir: File): String {
        val file = File(dir, "connector.log")
        if (!file.isFile) return ""
        return RandomAccessFile(file, "r").use {
            val bytes = ByteArray(minOf(it.length(), 65536).toInt())
            it.seek(it.length() - bytes.size)
            it.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
    }

    @Synchronized
    fun remove(dir: File) {
        File(dir, "connector.log").delete()
        File(dir, "previous.log").delete()
    }

    fun collect(input: InputStream, dir: File, named: Boolean, consume: (String) -> Boolean = { false },
                onMessage: (String, String?) -> Unit) {
        input.bufferedReader().use { reader ->
            val buffer = CharArray(2048)
            val line = StringBuilder()
            var overflow = false
            fun flush() {
                if (line.isNotEmpty() && !overflow) {
                    val raw = line.toString()
                    if (consume(raw)) {
                        line.setLength(0)
                        overflow = false
                        return
                    }
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    val message = json?.optString("message") ?: raw.takeIf { it in namedMessages }.orEmpty()
                    val protocol = if (message == "Registered tunnel connection") json?.optString("protocol")
                        ?.takeIf { it in setOf("quic", "http2") } else null
                    if (message.isNotEmpty()) onMessage(message, protocol)
                    if (!named) append(dir, quickAddress.replace(raw, "[temporary public URL]"))
                    else if (namedMessages.contains(message)) append(dir, message)
                    else if (json?.optString("level") in setOf("error", "fatal", "warn")) {
                        append(dir, "Connector reported a warning or error.")
                    }
                }
                line.setLength(0)
                overflow = false
            }
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                for (index in 0 until count) {
                    val char = buffer[index]
                    if (char == '\n') flush()
                    else if (line.length < 8192) line.append(char)
                    else overflow = true
                }
            }
            flush()
        }
    }

    private val quickAddress = Regex("""https://[a-z0-9-]+\.trycloudflare\.com""")
    private val namedMessages = setOf(
        "Starting tunnel", "Registered tunnel connection", "Unregistered tunnel connection",
        "Initiating graceful shutdown due to signal terminated", "Tunnel server stopped",
        "Metrics server stopped", "Provided Tunnel token is not valid.",
    )
}
