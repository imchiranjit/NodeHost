package com.nodehost.monitoring

import org.json.JSONObject
import kotlin.math.floor

internal class MonitoringFailure(val code: String, override val message: String) : IllegalArgumentException(message)

internal enum class PolicyAction { DISABLED, NOTIFY, STOP_SERVER, RESTART_SERVER }
internal enum class CpuNormalization { SINGLE_CORE, TOTAL_CAPACITY }

internal data class ResourcePolicy(
    val enabled: Boolean = false, val nodeHeapLimitMiB: Int? = null,
    val rssWarningMiB: Int = 512, val cpuWarningPercent: Int = 80,
    val cpuNormalization: CpuNormalization = CpuNormalization.SINGLE_CORE,
    val sustainedThresholdSeconds: Int = 30, val warningCooldownSeconds: Int = 300,
    val consecutiveSamples: Int = 3, val maximumRestarts: Int = 1,
    val onExcessiveMemory: PolicyAction = PolicyAction.NOTIFY, val onExcessiveCpu: PolicyAction = PolicyAction.NOTIFY,
) {
    fun wire(): Map<String, Any?> = mapOf("enabled" to enabled, "nodeHeapLimitMiB" to nodeHeapLimitMiB,
        "rssWarningMiB" to rssWarningMiB, "cpuWarningPercent" to cpuWarningPercent, "cpuNormalization" to cpuNormalization.name,
        "sustainedThresholdSeconds" to sustainedThresholdSeconds, "warningCooldownSeconds" to warningCooldownSeconds,
        "consecutiveSamples" to consecutiveSamples, "maximumRestarts" to maximumRestarts,
        "onExcessiveMemory" to onExcessiveMemory.name, "onExcessiveCpu" to onExcessiveCpu.name)

    companion object {
        fun parse(args: Map<*, *>, base: ResourcePolicy = ResourcePolicy()): ResourcePolicy = try {
            val normalization = enumArgument(args, "cpuNormalization", base.cpuNormalization)
            ResourcePolicy(
                boolArgument(args, "enabled", base.enabled),
                if ("nodeHeapLimitMiB" !in args) base.nodeHeapLimitMiB else {
                    if (args["nodeHeapLimitMiB"] == null || args["nodeHeapLimitMiB"] == JSONObject.NULL) null
                    else intArgument(args, "nodeHeapLimitMiB", 256, 16..8192)
                },
                intArgument(args, "rssWarningMiB", base.rssWarningMiB, 16..32768),
                intArgument(args, "cpuWarningPercent", base.cpuWarningPercent,
                    if (normalization == CpuNormalization.SINGLE_CORE) 1..6400 else 1..100),
                normalization, intArgument(args, "sustainedThresholdSeconds", base.sustainedThresholdSeconds, 3..1800),
                intArgument(args, "warningCooldownSeconds", base.warningCooldownSeconds, 30..86400),
                intArgument(args, "consecutiveSamples", base.consecutiveSamples, 2..30),
                intArgument(args, "maximumRestarts", base.maximumRestarts, 1..3),
                enumArgument(args, "onExcessiveMemory", base.onExcessiveMemory),
                enumArgument(args, "onExcessiveCpu", base.onExcessiveCpu),
            )
        } catch (_: IllegalArgumentException) {
            throw MonitoringFailure("INVALID_RESOURCE_POLICY", "Check the resource policy limits and actions.")
        }
    }
}

internal fun intArgument(args: Map<*, *>, name: String, default: Int, range: IntRange): Int {
    if (name !in args) return default
    val value = (args[name] as? Number)?.toDouble() ?: throw IllegalArgumentException(name)
    require(value in range.first.toDouble()..range.last.toDouble() && floor(value) == value) { name }
    return value.toInt()
}

internal fun boolArgument(args: Map<*, *>, name: String, default: Boolean): Boolean {
    if (name !in args) return default
    return args[name] as? Boolean ?: throw IllegalArgumentException(name)
}

internal inline fun <reified E : Enum<E>> enumArgument(args: Map<*, *>, name: String, default: E): E {
    if (name !in args) return default
    val value = args[name] as? String ?: throw IllegalArgumentException(name)
    return enumValueOf(value)
}

internal class ThresholdState {
    private var started: Long? = null
    private var previous: Long? = null
    private var consecutive = 0
    private var latched = false
    private var lastAlert: Long? = null

    fun update(value: Double?, limit: Double, now: Long, maxGap: Long, duration: Long, samples: Int, cooldown: Long): Long? {
        if (value == null || previous?.let { now <= it || now - it > maxGap } == true) {
            started = null
            consecutive = 0
        }
        previous = now
        if (value == null) return null
        if (value < limit) {
            started = null
            consecutive = 0
            if (value <= limit * 0.9) latched = false
            return null
        }
        if (latched) return null
        val since = started ?: now.also { started = it }
        consecutive++
        val span = now - since
        if (span < duration || consecutive < samples || lastAlert?.let { now - it < cooldown } == true) return null
        lastAlert = now
        latched = true
        return span
    }
}
