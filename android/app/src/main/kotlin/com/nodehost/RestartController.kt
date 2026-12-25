package com.nodehost

import org.json.JSONObject
import kotlin.math.pow
import kotlin.random.Random

enum class RestartMode { NEVER, ON_FAILURE, ALWAYS, UNLESS_STOPPED }

data class RestartPolicy(
    val mode: RestartMode = RestartMode.NEVER,
    val maxRetries: Int = 5,
    val initialDelayMs: Long = 1000,
    val maximumDelayMs: Long = 60000,
    val backoffMultiplier: Double = 2.0,
    val failureWindowMs: Long = 600000,
    val resetAfterHealthyMs: Long = 300000,
    val jitter: Boolean = false,
) {
    fun permits(failed: Boolean) = when (mode) {
        RestartMode.NEVER -> false
        RestartMode.ON_FAILURE -> failed
        RestartMode.ALWAYS, RestartMode.UNLESS_STOPPED -> true
    }

    fun delay(attempt: Int, random: Double = Random.nextDouble()): Long {
        val cap = (initialDelayMs * backoffMultiplier.pow(attempt - 1)).toLong().coerceAtMost(maximumDelayMs)
        return if (jitter) (cap * (0.75 + random * 0.25)).toLong() else cap
    }

    companion object {
        fun read(json: JSONObject?): RestartPolicy {
            val data = json ?: return RestartPolicy()
            return RestartPolicy(
                RestartMode.valueOf(data.optString("mode", "NEVER")), data.optInt("maxRetries", 5),
                data.optLong("initialDelayMs", 1000), data.optLong("maximumDelayMs", 60000),
                data.optDouble("backoffMultiplier", 2.0), data.optLong("failureWindowMs", 600000),
                data.optLong("resetAfterHealthyMs", 300000), data.optBoolean("jitter"),
            ).also {
                require(it.maxRetries in 0..50 && it.initialDelayMs in 100..3600000 &&
                    it.maximumDelayMs in it.initialDelayMs..3600000 && it.backoffMultiplier in 1.0..10.0 &&
                    it.failureWindowMs in 1000..86400000 && it.resetAfterHealthyMs in 1000..86400000) {
                    "INVALID_CONFIG: Check restart policy bounds"
                }
            }
        }
    }
}

class RestartBudget {
    data class Attempt(val number: Int, val delayMs: Long)
    private val recent = ArrayDeque<Long>()
    private var consecutive = 0

    fun next(now: Long, policy: RestartPolicy): Attempt? {
        while (recent.isNotEmpty() && now - recent.first() >= policy.failureWindowMs) recent.removeFirst()
        if (consecutive >= policy.maxRetries) return null
        recent.addLast(now)
        return Attempt(++consecutive, policy.delay(recent.size))
    }

    fun reset() {
        consecutive = 0
        recent.clear()
    }
}
