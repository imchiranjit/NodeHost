package com.nodehost

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LogManager(
    private val directory: (String) -> File,
    private val settings: HostingSettings,
    private val events: EventStream,
) {
    private data class Entry(val project: String, val time: Long, val order: Long, val run: String?, val generation: Long?,
                             val stream: String, val message: String) {
        fun fields() = mapOf("projectId" to project, "timestamp" to time, "runId" to run,
            "generation" to generation, "stream" to stream, "message" to message)
    }

    private val queue = ArrayBlockingQueue<Entry>(512)
    private val dropped = ConcurrentHashMap<String, AtomicInteger>()
    private val order = AtomicLong()
    private val disk = Any()
    private val cleared = mutableMapOf<String, Long>()

    init {
        Thread(::write, "NodeHost logs").apply { isDaemon = true; start() }
    }

    fun append(id: String, stream: String, message: String, run: String? = null, generation: Long? = null) {
        if (!queue.offer(Entry(id, System.currentTimeMillis(), order.incrementAndGet(), run, generation, stream, message.take(8192)))) {
            dropped.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
        }
    }

    fun collect(
        id: String, input: InputStream, stream: String, run: String, generation: Long,
        variables: Collection<String>, firstLine: ((String) -> Boolean)? = null,
    ) {
        val secrets = variables.flatMap { it.lines() }.filter(String::isNotEmpty).distinct().sortedByDescending(String::length)
        input.bufferedReader().use { reader ->
            val buffer = CharArray(2048)
            val line = StringBuilder()
            var initialLines = 2
            fun flush() {
                val consume = initialLines > 0 && line.length <= 8192 && firstLine?.invoke(line.toString()) == true
                initialLines--
                if (consume) { line.setLength(0); return }
                if (line.isEmpty()) return
                var safe = if (line.length > 8192) "[Oversized line omitted]" else line.toString()
                if (secrets.isNotEmpty() && line.length <= 8192) {
                    // Replace in one pass so a short value cannot modify an existing redaction marker.
                    safe = redact(safe, secrets)
                }
                append(id, stream, safe, run, generation)
                line.setLength(0)
            }
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                for (index in 0 until count) {
                    if (buffer[index] == '\n') flush() else if (line.length < 8193) line.append(buffer[index])
                }
            }
            flush()
        }
    }

    private fun redact(line: String, secrets: List<String>): String {
        var cursor = 0
        return buildString {
            while (cursor < line.length) {
                val secret = secrets.firstOrNull { line.startsWith(it, cursor) }
                if (secret == null) append(line[cursor++]) else {
                    append("[REDACTED]")
                    cursor += secret.length
                }
            }
        }
    }

    private fun write() {
        while (!Thread.currentThread().isInterrupted) {
            val entries = mutableListOf(queue.take())
            queue.drainTo(entries, 31)
            val limits = settings.read()
            for ((id, group) in entries.groupBy { it.project }) {
                val persisted = mutableListOf<Entry>()
                synchronized(disk) {
                    val dir = directory(id)
                    if (dir.parentFile?.isDirectory != true) continue
                    for (entry in group) {
                        if (entry.order <= (cleared[id] ?: 0)) continue
                        runCatching {
                            check(dir.isDirectory || dir.mkdir())
                            val file = File(dir, "entries.jsonl")
                            val record = JSONObject(entry.fields()).toString() + "\n"
                            if (file.length() + record.toByteArray().size > limits.logBytes) rotate(dir, limits.logFiles)
                            file.appendText(record)
                            persisted.add(entry)
                        }.onFailure { dropped.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet() }
                    }
                }
                val lost = dropped[id]?.getAndSet(0) ?: 0
                events.emit("log.batch", id, payload = mapOf(
                    "entries" to persisted.map { it.fields() + ("message" to it.message.take(512)) }, "dropped" to lost,
                ))
            }
        }
    }

    private fun rotate(dir: File, count: Int) {
        for (index in 9 downTo 1) {
            val file = File(dir, "entries.$index.jsonl")
            if (index + 1 >= count) file.delete() else if (file.isFile) {
                check(file.renameTo(File(dir, "entries.${index + 1}.jsonl")))
            }
        }
        val current = File(dir, "entries.jsonl")
        if (count == 1) check(!current.exists() || current.delete())
        else if (current.isFile) check(current.renameTo(File(dir, "entries.1.jsonl")))
    }

    fun read(id: String, query: String = "", stream: String? = null, run: String? = null, export: Boolean = false): String = synchronized(disk) {
        val dir = directory(id)
        val output = ArrayDeque<String>()
        var characters = 0
        val cap = if (export) 1048576 else 65536
        val files = listOf(File(dir, "previous.log"), File(dir, "current.log")) +
            (9 downTo 1).map { File(dir, "entries.$it.jsonl") } + File(dir, "entries.jsonl")
        for (file in files) {
            if (!file.isFile) continue
            // Legacy logs have no run or stream metadata. Read bounded tails from all retained files.
            val tail = RandomAccessFile(file, "r").use {
                it.seek(maxOf(0, it.length() - cap))
                if (it.filePointer > 0) it.readLine()
                val bytes = ByteArray((it.length() - it.filePointer).toInt())
                it.readFully(bytes)
                bytes.toString(Charsets.UTF_8)
            }
            tail.lineSequence().filter(String::isNotBlank).forEach { raw ->
                val objectLine = if (file.extension == "jsonl") runCatching { JSONObject(raw) }.getOrNull() else null
                val channel = objectLine?.optString("stream")
                val logRun = objectLine?.optString("runId")
                if (stream != null && channel != stream || run != null && logRun != run) return@forEach
                val line = if (objectLine == null) raw else
                    "${objectLine.optLong("timestamp")} [$channel] ${objectLine.optString("message")}"
                if (!line.contains(query, ignoreCase = true)) return@forEach
                output.addLast(line)
                characters += line.length + 1
                while (characters > cap) characters -= output.removeFirst().length + 1
            }
        }
        output.joinToString("\n")
    }

    fun clear(id: String) = synchronized(disk) {
        cleared[id] = order.get()
        dropped.remove(id)
        queue.removeAll { it.project == id }
        directory(id).listFiles().orEmpty().filter {
            it.name in setOf("previous.log", "current.log", "entries.jsonl") || it.name.matches(Regex("""entries\.\d+\.jsonl"""))
        }.forEach { check(it.delete()) { "STORAGE_ERROR: Could not clear logs" } }
    }
}
