package com.nodehost.terminal

import android.os.SystemClock
import com.nodehost.monitoring.MonitoredProcess
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue

internal class TerminalSession(
    val id: String, val generation: Long, val type: TerminalType, val project: String?,
    val directory: File, val relativeDirectory: String, var title: String, var columns: Int,
    var rows: Int, val profile: String?, val mutation: Boolean, val retainOutput: Boolean,
    capacity: Int, val startedAt: Long = System.currentTimeMillis(),
) {
    val started = SystemClock.elapsedRealtime()
    val buffer = TerminalBuffer(capacity)
    var state = TerminalState.CREATING
    var attachment: String? = null
    var process: Process? = null
    var observation: MonitoredProcess? = null
    var exit: Int? = null
    var error: String? = null
    @Volatile var stopRequested = false
        private set
    val writes = ArrayBlockingQueue<ByteArray>(24)
    val active get() = state in setOf(TerminalState.CREATING, TerminalState.STARTING, TerminalState.RUNNING, TerminalState.CLOSING)

    fun snapshot() = mapOf(
        "sessionId" to id, "generation" to generation, "sessionType" to type.name,
        "projectId" to project, "title" to title, "workingDirectory" to relativeDirectory,
        "columns" to columns, "rows" to rows, "environmentProfile" to profile,
        "startedAt" to startedAt, "uptimeMs" to if (active) SystemClock.elapsedRealtime() - started else null,
        "state" to state.name, "attachment" to if (attachment == null) "DETACHED" else "ATTACHED",
        "pid" to observation?.identity?.child?.pid, "processGroup" to observation?.identity?.child?.group,
        "processStartedTicks" to observation?.identity?.child?.startTicks,
        "exitCode" to exit, "error" to error, "outputEnd" to buffer.end(),
    )

    fun queue(kind: Int, bytes: ByteArray) {
        val frame = ByteArray(3 + bytes.size)
        frame[0] = kind.toByte()
        frame[1] = (bytes.size shr 8).toByte()
        frame[2] = bytes.size.toByte()
        bytes.copyInto(frame, 3)
        check(writes.offer(frame)) { "TERMINAL_INPUT_FAILED: The input queue is full." }
    }

    fun pump(output: OutputStream) {
        output.use {
            while (true) {
                val frame = writes.take()
                if (frame.isEmpty()) return
                it.write(frame)
                it.flush()
            }
        }
    }

    fun stopInput() {
        stopRequested = true
        writes.clear()
        writes.offer(ByteArray(0))
    }
}
