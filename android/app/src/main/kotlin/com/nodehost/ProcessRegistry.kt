package com.nodehost

import java.net.InetSocketAddress
import java.net.ServerSocket

/** Owned by the supervisor executor. A reservation lasts through connector cleanup. */
class ProcessRegistry {
    private val ports = mutableMapOf<Int, String>()

    fun reserve(id: String, port: Int) {
        require(port !in ports && isFree(port)) { "PORT_IN_USE: $port" }
        ports[port] = id
    }

    fun release(id: String, port: Int) {
        check(ports.remove(port, id)) { "Port reservation owner changed" }
    }

    private fun isFree(port: Int): Boolean = runCatching {
        ServerSocket().use {
            it.reuseAddress = true
            it.bind(InetSocketAddress("0.0.0.0", port))
        }
    }.isSuccess
}
