package com.nodehost.terminal

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel
import java.util.concurrent.atomic.AtomicBoolean

/** A coalesced availability notification. Output is pulled by offset in bounded batches. */
internal class TerminalEvents {
    private val main = Handler(Looper.getMainLooper())
    private val pending = AtomicBoolean()
    private var current: EventChannel.EventSink? = null
    private var owner: String? = null

    fun handler(token: String) = object : EventChannel.StreamHandler {
        override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
            current = events
            owner = token
            notifyChanged()
        }

        override fun onCancel(arguments: Any?) {
            if (owner == token) {
                current = null
                owner = null
            }
        }
    }

    fun notifyChanged() {
        if (pending.compareAndSet(false, true)) main.postDelayed({
            pending.set(false)
            current?.success(mapOf("type" to "terminal.changed"))
        }, 35)
    }
}
