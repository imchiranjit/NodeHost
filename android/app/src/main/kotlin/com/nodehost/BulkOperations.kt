package com.nodehost

import java.util.UUID

class BulkOperations(private val events: EventStream) {
    enum class Action { START, STOP, RESTART, RESTORE }

    data class Item(val id: String, val notBefore: Long, val restoreTunnel: Boolean = false)

    data class Result(val status: String, val message: String? = null) {
        fun snapshot() = mapOf("status" to status, "message" to message)
    }

    data class Active(val item: Item, val previousGeneration: Long?, val expires: Long)

    class Job(val action: Action, items: List<Item>, val serial: Boolean) {
        val id = UUID.randomUUID().toString()
        val pending = ArrayDeque(items)
        val active = mutableMapOf<String, Active>()
        val results = linkedMapOf<String, Result>()
        val finished get() = pending.isEmpty() && active.isEmpty()

        fun snapshot(): Map<String, Any?> = mapOf(
            "jobId" to id, "action" to action.name, "finished" to finished,
            "total" to (pending.size + active.size + results.size), "completed" to results.size,
            "successful" to results.filterValues { it.status == "SUCCEEDED" }.keys.toList(),
            "skipped" to results.filterValues { it.status == "SKIPPED" }.keys.toList(),
            "failed" to results.filterValues { it.status == "FAILED" }.mapValues { it.value.message },
            "results" to results.mapValues { it.value.snapshot() },
        )
    }

    private val jobs = linkedMapOf<String, Job>()

    fun create(action: Action, items: List<Item>, serial: Boolean = false): Job {
        require(jobs.values.none { !it.finished && (action != Action.STOP || it.action == Action.STOP) }) { "BUSY: A bulk operation is still active" }
        while (jobs.size >= 16) jobs.remove(jobs.keys.first())
        return Job(action, items, serial).also {
            jobs[it.id] = it
            publish(it)
        }
    }

    fun active() = jobs.values.filterNot { it.finished }
    fun status(id: String) = requireNotNull(jobs[id]) { "JOB_NOT_FOUND: Bulk job not found" }.snapshot()
    fun publish(job: Job) = events.emit(if (job.finished) "job.finished" else "job.progress", payload = job.snapshot())

    fun skipPending(id: String) {
        for (job in active().filter { it.action != Action.STOP }) {
            if (job.pending.removeAll { it.id == id }) {
                job.results[id] = Result("SKIPPED", "Cancelled by stop request")
                publish(job)
            }
        }
    }

    fun cancelStarts() {
        for (job in active().filter { it.action != Action.STOP }) {
            while (job.pending.isNotEmpty()) job.results[job.pending.removeFirst().id] =
                Result("SKIPPED", "Cancelled by stop all")
            publish(job)
        }
    }
}
