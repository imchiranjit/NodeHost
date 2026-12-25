package com.nodehost

enum class ServerState {
    STOPPED, STARTING, RUNNING, UNHEALTHY, RESTARTING, STOPPING, FAILED;

    fun canTransitionTo(next: ServerState): Boolean = this == next || next in when (this) {
        STOPPED -> setOf(STARTING, FAILED)
        STARTING -> setOf(RUNNING, STOPPING, FAILED, RESTARTING)
        RUNNING -> setOf(UNHEALTHY, STOPPING, FAILED, RESTARTING)
        UNHEALTHY -> setOf(RUNNING, STOPPING, FAILED, RESTARTING)
        RESTARTING -> setOf(STARTING, STOPPED, FAILED)
        STOPPING -> setOf(STOPPED, FAILED, RESTARTING)
        FAILED -> setOf(STOPPED, STARTING, RESTARTING)
    }
}

class ServerStateMachine {
    private val states = mutableMapOf<String, ServerState>()

    operator fun get(id: String) = states[id] ?: ServerState.STOPPED

    fun transition(id: String, next: ServerState) {
        val previous = this[id]
        check(previous.canTransitionTo(next)) { "Invalid server transition $previous to $next" }
        if (next == ServerState.STOPPED) states.remove(id) else states[id] = next
    }

    fun remove(id: String) { states.remove(id) }
}
