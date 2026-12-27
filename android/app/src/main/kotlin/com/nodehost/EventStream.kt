package com.nodehost

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel
import java.time.Instant
import java.util.UUID

class EventStream {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Map<String, Any?>>()
    private val session = UUID.randomUUID().toString()
    private var sequence = 0L
    private var sink: EventChannel.EventSink? = null
    private var owner: Any? = null
    private var scheduled = false

    fun handler(): EventChannel.StreamHandler {
        val token = Any()
        return object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                synchronized(lock) {
                    queue.clear()
                    owner = token
                    sink = events
                }
                emit("snapshot.required")
            }

            override fun onCancel(arguments: Any?) {
                synchronized(lock) {
                    if (owner == token) {
                        queue.clear()
                        owner = null
                        sink = null
                    }
                }
            }
        }
    }

    fun emit(type: String, id: String? = null, generation: Long? = null, payload: Map<String, Any?> = emptyMap()) {
        synchronized(lock) {
            val number = ++sequence
            if (sink == null) return
            if (queue.size >= 128) {
                val replaceable = queue.firstOrNull { it["type"] in lowPriority }
                if (replaceable != null) queue.remove(replaceable)
                else if (type in lowPriority) return
                else queue.removeFirst()
            }
            queue.addLast(mapOf(
                "version" to 1, "session" to session, "sequence" to number, "type" to type,
                "projectId" to id, "generation" to generation, "timestamp" to Instant.now().toString(), "payload" to payload,
            ))
            if (!scheduled) {
                scheduled = true
                main.post(::deliver)
            }
        }
    }

    private fun deliver() {
        val (destination, batch) = synchronized(lock) {
            val items = buildList { repeat(minOf(32, queue.size)) { add(queue.removeFirst()) } }
            scheduled = queue.isNotEmpty()
            if (scheduled) main.post(::deliver)
            sink to items
        }
        batch.forEach { destination?.success(it) }
    }
    private companion object {
        val lowPriority = setOf("monitoring.sampleBatch", "monitoring.storageProgress", "git.operationProgress", "git.statusChanged", "media.jobProgress")
    }
}
