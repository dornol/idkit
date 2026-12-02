package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.nanoid.NanoIdGenerator
import io.github.dornol.idkit.ulid.UlidIdGenerator
import io.github.dornol.idkit.worker.LeaseRecoveryStatus
import io.github.dornol.idkit.worker.WorkerIdLease
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.function.Supplier

class IdKitEndpointTest {
    @Test
    fun `endpoint starts and lists every generator when several IdGenerator beans exist`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdKitEndpointAutoConfiguration::class.java))
            .withBean("ulid", IdGenerator::class.java, Supplier<IdGenerator<*>> { UlidIdGenerator() })
            .withBean("nano", IdGenerator::class.java, Supplier<IdGenerator<*>> { NanoIdGenerator() })
            .run { context ->
                assertNull(context.startupFailure, "multiple generators must not break startup")
                val info = context.getBean(IdKitEndpoint::class.java).info()
                assertNull(info["generator"], "no single generator to report")
                assertEquals(
                    setOf(UlidIdGenerator::class.java.name, NanoIdGenerator::class.java.name),
                    (info["generators"] as List<*>).toSet(),
                )
            }
    }

    @Test
    fun `endpoint reports the lease currently selected by recovery`() {
        val initial = TestLease(workerId = 1, valid = false)
        val recovered = TestLease(workerId = 7, valid = true)
        val status = object : LeaseRecoveryStatus {
            override val currentLease: WorkerIdLease = recovered
            override val isRecovering = false
            override val lastRecoveryFailure: Throwable? = null
            override val recoveryAttempts = 1L
            override val recoveryFailures = 0L
        }
        val generator = object : IdGenerator<Long> { override fun nextId() = 1L }

        val info = IdKitEndpoint(generator, initial, status).info()

        assertEquals(7, info["workerId"])
        assertEquals(true, info["leaseValid"])
        assertEquals(generator.javaClass.name, info["generator"])
    }

    private class TestLease(override val workerId: Int, private val valid: Boolean) : WorkerIdLease {
        override val datacenterId: Int = 0
        override val isValid: Boolean get() = valid
        override fun close() = Unit
    }
}
