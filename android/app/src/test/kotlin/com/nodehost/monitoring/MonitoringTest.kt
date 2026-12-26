package com.nodehost.monitoring

import org.junit.Assert.*
import org.junit.Test

class MonitoringTest {
    private val parent = ProcStat(120, "S", 7, 7, 311, 2, 1, 1)
    private val child = ProcStat(121, "S", 120, 121, 312, 10, 4, 7)

    @Test fun procStatHandlesSpacesAndParentheses() {
        val raw = "121 (node ) fixture) S 120 121 22 0 -1 0 40 0 0 0 10 4 0 0 20 0 7 0 312 5000 60"
        assertEquals(child, ProcStat.parse(raw))
        assertNull(ProcStat.parse("121 (truncated) S 1"))
    }

    @Test fun identityRejectsPidReuseGroupChangesAndExit() {
        val identity = ProcessIdentity(parent, child)
        assertTrue(identity.matches(parent, child))
        assertFalse(identity.matches(parent.copy(startTicks = 999), child))
        assertFalse(identity.matches(parent, child.copy(startTicks = 999)))
        assertFalse(identity.matches(parent, child.copy(group = 9)))
        assertFalse(identity.matches(parent, child.copy(parent = 9)))
        assertFalse(identity.matches(parent, child.copy(state = "Z")))
    }

    @Test fun cpuUsesTicksElapsedAndExplicitNormalization() {
        assertEquals(200.0, cpuPercent(0, 500, 1000, 250, 1)!!, 0.001)
        assertEquals(25.0, cpuPercent(0, 500, 1000, 250, 8)!!, 0.001)
        assertNull(cpuPercent(null, 500, 1000, 250, 1))
        assertNull(cpuPercent(500, 499, 1000, 250, 1))
        assertNull(cpuPercent(1, 500, 0, 250, 1))
        assertNull(cpuPercent(1, 500, 1000, -1, 1))
    }

    @Test fun memoryUnitsAndCounterResets() {
        assertEquals(4096L, ProcReader.kib(mapOf("VmRSS" to "4 kB"), "VmRSS"))
        assertNull(ProcReader.kib(mapOf("VmRSS" to "4 B"), "VmRSS"))
        assertNull(ProcReader.kib(emptyMap(), "VmRSS"))
        assertNull(Metric(null, "bytes", "PROC_STATUS").wire()["value"])
        assertEquals(2048.0, counterRate(500, 1524, 500)!!, 0.001)
        assertNull(counterRate(500, 20, 500))
        assertNull(counterRate(-1, 20, 500))
    }

    @Test fun cooldownMissingSamplesAndHysteresis() {
        val threshold = ThresholdState()
        fun update(value: Double?, time: Long) =
            threshold.update(value, 100.0, time, 1500, 2000, 3, 4000)
        assertNull(update(110.0, 0))
        assertNull(update(110.0, 1000))
        assertNull(update(null, 2000))
        assertNull(update(110.0, 3000))
        assertNull(update(110.0, 4000))
        assertEquals(2000L, update(110.0, 5000))
        assertNull(update(95.0, 6000))
        assertNull(update(110.0, 7000))
        assertNull(update(89.0, 8000))
        assertNull(update(110.0, 9000))
        assertNull(update(110.0, 10000))
        assertEquals(2000L, update(110.0, 11000))
    }

    @Test fun policyDefaultsAndValidation() {
        assertFalse(ResourcePolicy().enabled)
        assertEquals(PolicyAction.NOTIFY, ResourcePolicy().onExcessiveMemory)
        assertNull(ResourcePolicy().nodeHeapLimitMiB)
        for (args in listOf(mapOf("cpuWarningPercent" to 1.5), mapOf("nodeHeapLimitMiB" to 0),
            mapOf("cpuWarningPercent" to 101, "cpuNormalization" to "TOTAL_CAPACITY"),
            mapOf("onExcessiveMemory" to "KILL_PID"))) {
            assertEquals("INVALID_RESOURCE_POLICY",
                (runCatching { ResourcePolicy.parse(args) }.exceptionOrNull() as MonitoringFailure).code)
        }
    }

    @Test fun aggregationCountsValidAndMissingIndependently() {
        val row = MetricPoint(1, "fixture", 77, "NODE_SERVER", "cpuPercent", 1000L,
            "PROC_STAT", "MEASURED", "percent_one_core", 2.0, 8.0, 10.0, 2, 1)
        val added = row.copy(minimum = 3.0, maximum = 12.0, total = 15.0, count = 2, missing = 2)
        val merged = MetricsRepository.merge(row, added)
        assertEquals(4, merged.count)
        assertEquals(3, merged.missing)
        assertEquals(2.0, merged.minimum)
        assertEquals(12.0, merged.maximum)
        assertEquals(6.25, MetricsRepository.wire(merged, "AVERAGE")["value"])
    }

    @Test fun prometheusAllowlistFiltersLabelsAndNonFiniteValues() {
        val values = TunnelMetrics.parse("""
            # HELP cloudflared_tunnel_ha_connections HA connections
            cloudflared_tunnel_ha_connections 4
            cloudflared_tunnel_total_requests 8
            cloudflared_tunnel_request_errors NaN
            cloudflared_tunnel_concurrent_requests_per_tunnel{tunnel_id="one"} 2
            cloudflared_tunnel_concurrent_requests_per_tunnel{tunnel_id="two"} 3
            ignored_total 65535
        """.trimIndent())
        assertEquals(mapOf("tunnelConnections" to 4.0, "tunnelRequests" to 8.0, "tunnelInFlight" to 5.0), values)
    }
}
