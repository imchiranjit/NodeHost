package com.nodehost

import android.os.SystemClock
import com.nodehost.monitoring.*
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class TunnelManager(
    private val repository: TunnelRepository,
    private val runtime: TunnelRuntime,
    private val work: Executor,
    private val readers: Executor,
    private val projectDir: (String) -> File,
    private val projectPort: (String) -> Int,
    private val readyPort: (String) -> Int?,
    private val limit: () -> Int,
    private val events: EventStream,
) {
    private val logs = TunnelLogCollector()
    private val probes = Executors.newFixedThreadPool(6)
    // All session state is owned by the server supervisor's serialized executor.
    private val sessions = mutableMapOf<String, Session>()
    private val states = mutableMapOf<String, TunnelState>()
    private var generation = System.currentTimeMillis() * 1000

    private data class Session(
        val process: Process,
        val observed: MonitoredProcess,
        val generation: Long,
        val started: Long,
        val config: TunnelConfig,
        var url: String?,
        var metricsPort: Int? = null,
        var connectorId: String? = null,
        var protocol: String? = null,
        var connectedAtLeastOnce: Boolean = false,
        var disconnectedAt: Long? = null,
        var readinessPending: Boolean = false,
        var publicProbePending: Boolean = false,
        var nextReadyProbe: Long = 0,
        var nextPublicProbe: Long = 0,
        var connectionEpoch: Long = 0,
        var stopping: Boolean = false,
        var restart: Boolean = false,
        var failure: String? = null,
    )

    fun runtimeInfo() = runtime.info()

    fun configure(id: String, args: Map<*, *>) {
        projectPort(id)
        val old = repository.get(id)?.config() ?: TunnelConfig()
        val mode = args["mode"] as? String ?: old.mode
        require(mode in setOf("quick", "named")) { "Invalid tunnel mode." }
        val enabled = args["enabled"] as? Boolean ?: old.enabled
        if (active(id)) {
            require(!enabled && args.keys.all { it == "id" || it == "enabled" }) {
                "Stop the tunnel before editing its configuration."
            }
            stop(id)
        }
        val config = TunnelConfig(
            enabled, mode,
            if (mode == "named") TunnelConfig.hostname(args["hostname"] as? String ?: old.hostname) else null,
            mode == "named" && (args["accessProtected"] as? Boolean ?: old.accessProtected),
        )
        repository.save(id, config, (args["token"] as? String)?.trim()?.takeIf { it.isNotEmpty() })
    }

    fun start(id: String, confirmed: Boolean) {
        projectPort(id)
        require(confirmed) { "Confirm remote exposure before starting the tunnel." }
        require(!active(id)) { "Tunnel is already active." }
        require(sessions.size < limit()) { "CONCURRENCY_LIMIT: Concurrent tunnel limit reached" }
        val row = requireNotNull(repository.get(id)?.takeIf { it.enabled }) { "Enable remote access first." }
        val port = requireNotNull(readyPort(id)) { "Start the local server and wait for it to be ready." }
        val config = row.config()
        val dir = projectDir(id)
        val token = if (config.mode == "named") repository.token(row) else null
        val process = try {
            runtime.start(port, config, dir, token)
        } finally {
            token?.fill(0)
        }
        val now = SystemClock.elapsedRealtime()
        val nextGeneration = ++generation
        val session = Session(process, MonitoredProcess(id, nextGeneration, ProcessRole.CLOUDFLARED, process, now),
            nextGeneration, now, config, config.hostname?.let { "https://$it" })
        sessions[id] = session
        publish(id, TunnelState(TunnelPhase.STARTING, session.generation, session.url, now))
        logs.append(dir, "[NodeHost] Starting connector")
        readers.execute {
            runCatching {
                logs.collect(process.inputStream, dir, config.mode == "named", session.observed::accept) { message, protocol ->
                    val metrics = metricsLine.matchEntire(message)?.groupValues?.get(1)?.toIntOrNull()
                    val connector = connectorLine.matchEntire(message)?.groupValues?.get(1)
                    val url = if (config.mode == "quick") TunnelConfig.quickUrl(message) else null
                    if (metrics != null || connector != null || url != null || protocol != null) work.execute {
                        if (sessions[id]?.generation == session.generation && !session.stopping) {
                            if (metrics != null && metrics in 1..65535) session.metricsPort = metrics
                            if (connector != null) session.connectorId = connector
                            if (protocol != null) session.protocol = protocol
                            if (url != null && session.url == null) {
                                session.url = url
                                publish(id, states.getValue(id).copy(publicUrl = url))
                            }
                        }
                    }
                }
            }
        }
    }

    fun restart(id: String, confirmed: Boolean) {
        projectPort(id)
        require(confirmed) { "Confirm remote exposure before restarting the tunnel." }
        requireNotNull(readyPort(id)) { "Start the local server and wait for it to be ready." }
        val session = sessions[id]
        if (session == null) start(id, true)
        else stopSession(id, session, restart = true)
    }

    fun stop(id: String) {
        sessions[id]?.let { stopSession(id, it) }
    }

    fun stopAll() {
        sessions.keys.toList().forEach(::stop)
    }

    private fun stopSession(id: String, session: Session, restart: Boolean = false, failure: String? = null) {
        session.restart = restart
        if (session.stopping) return
        session.stopping = true
        session.failure = failure
        session.url = null
        publish(id, TunnelState(TunnelPhase.STOPPING, session.generation, error = failure))
        // The native launcher sends SIGTERM to its child group, then SIGKILL after five seconds.
        // Closing the Process streams via destroy() is safe once the launcher has its own handles.
        session.process.destroy()
    }

    internal fun monitoringTargets() = sessions.mapNotNull { (id, session) ->
        if (!session.process.isAlive) null else ProcessTarget(session.observed, id, phase(id).name,
            tunnelPort = session.metricsPort, connectorId = session.connectorId, reconnects = session.connectionEpoch,
            tunnelProtocol = session.protocol)
    }

    fun activeCount() = sessions.size
    fun phase(id: String) = states[id]?.phase ?: TunnelPhase.STOPPED

    fun active(id: String) = sessions.containsKey(id)

    fun snapshot(id: String): Map<String, Any?> {
        val port = projectPort(id)
        val row = repository.get(id)
        val config = (row?.config() ?: TunnelConfig()).toMap(row?.tokenCiphertext != null)
        return (states[id] ?: TunnelState()).toMap(id, port, config)
    }

    fun readLogs(id: String): String {
        projectPort(id)
        return logs.read(projectDir(id))
    }

    fun remove(id: String) {
        projectPort(id)
        require(!active(id)) { "Stop the tunnel before removing its configuration." }
        repository.remove(id)
        states.remove(id)
        logs.remove(projectDir(id))
    }

    fun tick() {
        val now = SystemClock.elapsedRealtime()
        for ((id, session) in sessions.toMap()) {
            if (!session.process.isAlive) {
                sessions.remove(id)
                val code = session.process.exitValue()
                val failure = session.failure ?: if (session.stopping) null else "Connector exited ($code). See tunnel logs."
                publish(id, TunnelState(
                    if (failure == null) TunnelPhase.STOPPED else TunnelPhase.FAILED, session.generation,
                    error = failure,
                ))
                logs.append(projectDir(id), "[NodeHost] Connector exited ($code)")
                if (session.restart) runCatching { start(id, true) }.onFailure {
                    publish(id, TunnelState(TunnelPhase.FAILED, session.generation, error = it.message))
                }
                continue
            }
            if (session.stopping) continue
            if (!session.connectedAtLeastOnce && now - session.started >= START_TIMEOUT ||
                session.config.mode == "quick" && session.url == null && now - session.started >= START_TIMEOUT) {
                stopSession(id, session, failure = "Connector startup timed out. See tunnel logs.")
                continue
            }
            val disconnectedAt = session.disconnectedAt
            if (disconnectedAt != null && now - disconnectedAt >= RECONNECT_TIMEOUT) {
                stopSession(id, session, failure = "Connector could not reconnect in time.")
                continue
            }
            checkReadiness(id, session, now)
            checkPublic(id, session, now)
        }
    }

    private fun checkReadiness(id: String, session: Session, now: Long) {
        val port = session.metricsPort ?: return
        val connectorId = session.connectorId ?: return
        if (session.readinessPending || now < session.nextReadyProbe) return
        session.readinessPending = true
        session.nextReadyProbe = now + 1500
        probes.execute {
            val connected = runCatching { runtime.connected(port, connectorId) }.getOrDefault(false)
            work.execute result@{
                if (sessions[id]?.generation != session.generation || session.stopping) return@result
                session.readinessPending = false
                val state = states.getValue(id)
                if (connected) {
                    session.connectedAtLeastOnce = true
                    session.disconnectedAt = null
                    if (state.phase != TunnelPhase.CONNECTED) session.nextPublicProbe = 0
                    publish(id, state.copy(phase = TunnelPhase.CONNECTED))
                } else if (session.connectedAtLeastOnce) {
                    if (session.disconnectedAt == null) {
                        session.disconnectedAt = SystemClock.elapsedRealtime()
                        session.connectionEpoch++
                    }
                    publish(id, state.copy(phase = TunnelPhase.RECONNECTING, publicVerified = false))
                }
            }
        }
    }

    private fun checkPublic(id: String, session: Session, now: Long) {
        val url = session.url ?: return
        if (session.config.accessProtected || states.getValue(id).phase != TunnelPhase.CONNECTED ||
            session.publicProbePending || now < session.nextPublicProbe) return
        session.publicProbePending = true
        session.nextPublicProbe = now + 12000
        val epoch = session.connectionEpoch
        probes.execute {
            val verified = runCatching { runtime.verifyPublic(url) }.getOrDefault(false)
            work.execute result@{
                if (sessions[id]?.generation != session.generation || session.stopping) return@result
                session.publicProbePending = false
                val state = states.getValue(id)
                if (session.connectionEpoch == epoch && state.phase == TunnelPhase.CONNECTED) {
                    publish(id, state.copy(publicVerified = verified))
                }
            }
        }
    }

    private fun publish(id: String, state: TunnelState) {
        val previous = states.put(id, state)
        if (previous == state) return
        events.emit("tunnel.state", id, state.generation, mapOf("phase" to state.phase.name, "publicVerified" to state.publicVerified))
        if (previous?.publicUrl != state.publicUrl) {
            events.emit("tunnel.urlChanged", id, state.generation, mapOf("publicUrl" to state.publicUrl))
        }
    }

    private companion object {
        const val START_TIMEOUT = 55_000L
        const val RECONNECT_TIMEOUT = 75_000L
        val metricsLine = Regex("""Starting metrics server on 127\.0\.0\.1:(\d{1,5})/metrics""")
        val connectorLine = Regex("""Generated Connector ID: ([a-f0-9-]{36})""")
    }
}
