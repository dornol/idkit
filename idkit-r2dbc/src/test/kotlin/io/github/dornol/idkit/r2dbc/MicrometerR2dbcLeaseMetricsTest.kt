package io.github.dornol.idkit.r2dbc

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MicrometerR2dbcLeaseMetricsTest {
    private val registry = SimpleMeterRegistry()

    private fun counter(name: String) = registry.get("idkit.r2dbc.lease.$name").counter().count()
    private fun active() = registry.get("idkit.r2dbc.lease.active").gauge().value()

    @Test
    fun `records lease lifecycle counters and active gauge`() {
        val metrics = MicrometerR2dbcLeaseMetrics(registry)

        metrics.acquired()
        metrics.heartbeatSucceeded()
        metrics.heartbeatFailed()
        metrics.released()
        metrics.acquisitionFailed()
        metrics.activeLeases(3)

        assertEquals(1.0, counter("acquired"))
        assertEquals(1.0, counter("acquisition.failed"))
        assertEquals(1.0, counter("heartbeat.succeeded"))
        assertEquals(1.0, counter("heartbeat.failed"))
        assertEquals(1.0, counter("released"))
        assertEquals(3.0, active())
    }

    @Test
    fun `the active gauge follows acquisitions and releases and never goes negative`() {
        val metrics = MicrometerR2dbcLeaseMetrics(registry)
        assertEquals(0.0, active())

        repeat(3) { metrics.acquired() }
        assertEquals(3.0, active())
        metrics.released()
        assertEquals(2.0, active())
        repeat(5) { metrics.released() }
        assertEquals(0.0, active(), "extra releases must not drive the gauge below zero")
        assertEquals(6.0, counter("released"))

        metrics.activeLeases(-4)
        assertEquals(0.0, active(), "a negative snapshot is clamped to zero")
        metrics.activeLeases(7)
        metrics.acquired()
        assertEquals(8.0, active(), "acquisitions count on top of the last snapshot")
    }

    @Test
    fun `a custom prefix names every meter`() {
        val metrics = MicrometerR2dbcLeaseMetrics(registry, prefix = "custom.leases")
        metrics.acquired()
        metrics.acquisitionFailed()

        assertEquals(1.0, registry.get("custom.leases.acquired").counter().count())
        assertEquals(1.0, registry.get("custom.leases.acquisition.failed").counter().count())
        assertEquals(1.0, registry.get("custom.leases.active").gauge().value())
        assertNull(registry.find("idkit.r2dbc.lease.acquired").counter())
    }
}
