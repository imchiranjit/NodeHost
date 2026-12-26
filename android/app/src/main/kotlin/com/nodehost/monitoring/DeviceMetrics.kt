package com.nodehost.monitoring

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.StatFs

internal class DeviceMetrics(private val context: Context, private val cores: Int) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private data class Traffic(val rx: Long, val tx: Long, val time: Long, val transport: String?)
    private var previous: Traffic? = null

    fun reset() { previous = null }
    fun interactive() = power.isInteractive
    fun constrained() = power.isPowerSaveMode || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE

    fun device(): Map<String, Metric> {
        val ram = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val disk = runCatching { StatFs(context.filesDir.path) }.getOrNull()
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1)?.takeIf { it > 0 }
        val status = when (battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING"
            BatteryManager.BATTERY_STATUS_FULL -> "FULL"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "NOT_CHARGING"
            else -> null
        }
        val plug = when (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
            0 -> "UNPLUGGED"
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "WIRELESS"
            BatteryManager.BATTERY_PLUGGED_DOCK -> "DOCK"
            else -> null
        }
        val batteryTemperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeUnless { it == Int.MIN_VALUE }?.div(10.0)
        return linkedMapOf(
            "androidVersion" to Metric(Build.VERSION.RELEASE, "version", "ANDROID_BUILD"),
            "architecture" to Metric(Build.SUPPORTED_ABIS.firstOrNull(), "abi", "ANDROID_BUILD"),
            "logicalCores" to Metric(cores, "count", "SYSCONF"),
            "deviceCpuPercent" to Metric(null, "percent", "ANDROID", reason = "WHOLE_DEVICE_CPU_NOT_AVAILABLE"),
            "totalRamBytes" to Metric(ram.totalMem, "bytes", "ANDROID_ACTIVITY_MANAGER"),
            "availableRamBytes" to Metric(ram.availMem, "bytes", "ANDROID_ACTIVITY_MANAGER"),
            "lowMemory" to Metric(ram.lowMemory, "boolean", "ANDROID_ACTIVITY_MANAGER"),
            "availableDiskBytes" to Metric(disk?.availableBytes, "bytes", "ANDROID_STATFS"),
            "totalDiskBytes" to Metric(disk?.totalBytes, "bytes", "ANDROID_STATFS"),
            "batteryPercent" to Metric(if (level != null && scale != null && level <= scale) level * 100.0 / scale else null,
                "percent", "ANDROID_BATTERY"),
            "batteryStatus" to Metric(status, "state", "ANDROID_BATTERY"),
            "chargingSource" to Metric(plug, "state", "ANDROID_BATTERY"),
            "batteryTemperature" to Metric(batteryTemperature, "celsius", "ANDROID_BATTERY"),
            "batterySaver" to Metric(power.isPowerSaveMode, "boolean", "ANDROID_POWER_MANAGER"),
            "thermalStatus" to Metric(listOf("NONE", "LIGHT", "MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")
                .getOrNull(power.currentThermalStatus), "state", "ANDROID_POWER_MANAGER"),
        )
    }

    fun network(now: Long): Map<String, Metric> {
        val network = connectivity.activeNetwork
        val capabilities = connectivity.getNetworkCapabilities(network)
        val transport = capabilities?.let {
            listOf(NetworkCapabilities.TRANSPORT_VPN to "VPN", NetworkCapabilities.TRANSPORT_WIFI to "WI_FI",
                NetworkCapabilities.TRANSPORT_CELLULAR to "CELLULAR", NetworkCapabilities.TRANSPORT_ETHERNET to "ETHERNET",
                NetworkCapabilities.TRANSPORT_BLUETOOTH to "BLUETOOTH").firstOrNull { pair -> it.hasTransport(pair.first) }?.second
                ?: "OTHER"
        }
        val rx = TrafficStats.getUidRxBytes(Process.myUid())
        val tx = TrafficStats.getUidTxBytes(Process.myUid())
        val old = previous?.takeIf { it.transport == transport }
        previous = Traffic(rx, tx, now, transport)
        fun traffic(value: Number?, unit: String, reason: String) = Metric(value?.takeIf { it.toDouble() >= 0 },
            unit, "ANDROID_TRAFFIC_STATS_UID", reason = reason.takeIf { value == null || value.toDouble() < 0 })
        return linkedMapOf(
            "uidReceivedBytes" to traffic(rx, "bytes", "UID_COUNTER_UNSUPPORTED"),
            "uidTransmittedBytes" to traffic(tx, "bytes", "UID_COUNTER_UNSUPPORTED"),
            "uidDownloadRate" to traffic(counterRate(old?.rx, rx, now - (old?.time ?: now)), "bytes_per_second", "VALID_DELTA_REQUIRED"),
            "uidUploadRate" to traffic(counterRate(old?.tx, tx, now - (old?.time ?: now)), "bytes_per_second", "VALID_DELTA_REQUIRED"),
            "networkTransport" to Metric(transport, "state", "ANDROID_CONNECTIVITY"),
            "networkAvailable" to Metric(network != null, "boolean", "ANDROID_CONNECTIVITY"),
            "networkValidated" to Metric(capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), "boolean", "ANDROID_CONNECTIVITY"),
            "networkMetered" to Metric(connectivity.isActiveNetworkMetered.takeIf { network != null }, "boolean", "ANDROID_CONNECTIVITY"),
        )
    }
}
