package com.nodehost

import android.os.SystemClock

enum class TunnelPhase { STOPPED, STARTING, CONNECTED, RECONNECTING, STOPPING, FAILED }

data class TunnelState(
    val phase: TunnelPhase = TunnelPhase.STOPPED,
    val generation: Long? = null,
    val publicUrl: String? = null,
    val started: Long? = null,
    val publicVerified: Boolean = false,
    val error: String? = null,
) {
    fun toMap(id: String, port: Int, config: Map<String, Any?>) = mapOf(
        "id" to id, "phase" to phase.name, "generation" to generation,
        "localUrl" to "http://127.0.0.1:$port", "publicUrl" to publicUrl,
        "connectorConnected" to (phase == TunnelPhase.CONNECTED),
        "publicVerified" to publicVerified, "error" to error, "config" to config,
        "uptimeSeconds" to (started?.let { (SystemClock.elapsedRealtime() - it) / 1000 } ?: 0L),
    )
}
