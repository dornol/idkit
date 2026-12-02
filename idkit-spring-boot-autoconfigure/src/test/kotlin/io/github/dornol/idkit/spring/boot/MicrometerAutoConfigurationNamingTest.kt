package io.github.dornol.idkit.spring.boot

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MicrometerAutoConfigurationNamingTest {
    @Test
    fun `JDBC lease metrics use the configured prefix`() {
        val registry = SimpleMeterRegistry()
        val properties = IdKitProperties().apply { metrics.prefix = "custom.prefix" }

        JdbcMicrometerIdKitAutoConfiguration().jdbcLeaseMetrics(registry, properties)

        val names = registry.meters.map { it.id.name }.toSet()
        assertTrue("custom.prefix.jdbc.lease.acquired" in names, "unexpected meter names: $names")
        assertFalse(names.any { it.contains("\${") }, "meter names must not contain a literal template: $names")
    }

    @Test
    fun `Redis lease metrics use the configured prefix`() {
        val registry = SimpleMeterRegistry()
        val properties = IdKitProperties().apply { metrics.prefix = "custom.prefix" }

        RedisMicrometerIdKitAutoConfiguration().redisLeaseMetrics(registry, properties)

        val names = registry.meters.map { it.id.name }.toSet()
        assertTrue("custom.prefix.redis.lease.acquired" in names, "unexpected meter names: $names")
        assertFalse(names.any { it.contains("\${") }, "meter names must not contain a literal template: $names")
    }
}
