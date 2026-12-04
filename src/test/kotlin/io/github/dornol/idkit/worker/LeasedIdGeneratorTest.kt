package io.github.dornol.idkit.worker

import io.github.dornol.idkit.IdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class LeasedIdGeneratorTest {
    @Test
    fun `delegates while lease is valid and fails closed after invalidation`() {
        val lease = TestLease()
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId(): Long = 42L
        }, lease)

        assertEquals(42L, generator.nextId())
        lease.valid = false
        assertThrows<IllegalStateException> { generator.nextId() }
    }

    @Test
    fun `batch generation checks lease for every id`() {
        val lease = TestLease()
        var calls = 0
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId(): Long {
                calls++
                if (calls == 2) lease.valid = false
                return calls.toLong()
            }
        }, lease)

        assertThrows<IllegalStateException> { generator.nextIds(3) }
        assertEquals(2, calls)
    }

    @Test
    fun `nextIds rejects a negative count and returns an empty list for zero without touching the delegate`() {
        val lease = TestLease()
        var calls = 0
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId(): Long = (++calls).toLong()
        }, lease)

        assertEquals("count must be >= 0, but was -1", assertThrows<IllegalArgumentException> { generator.nextIds(-1) }.message)
        assertEquals(emptyList<Long>(), generator.nextIds(0))
        lease.valid = false
        assertEquals(emptyList<Long>(), generator.nextIds(0), "an empty batch emits nothing, so it needs no lease")
        assertEquals(0, calls)
    }

    @Test
    fun `nextIds returns ids in order while the lease stays valid`() {
        var next = 0L
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId(): Long = ++next
        }, TestLease())
        assertEquals(listOf(1L, 2L, 3L), generator.nextIds(3))
    }

    @Test
    fun `close releases the lease and the generator then fails closed`() {
        val lease = TestLease()
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId(): Long = 1L
        }, lease)

        generator.close()

        assertEquals(1, lease.closeCalls)
        val failure = assertThrows<IllegalStateException> { generator.nextId() }
        assertEquals("Worker identity lease is no longer valid; refusing to generate an ID", failure.message)
    }

    @Test
    fun `IdKitGenerators snowflake over a lease uses the lease identity and guards every id`() {
        val lease = TestLease(workerId = 7, datacenterId = 3)
        val generator = io.github.dornol.idkit.IdKitGenerators.snowflake(lease)

        val components = io.github.dornol.idkit.flake.FlakeIdParser().decompose(generator.nextId())
        assertEquals(7, components.workerId)
        assertEquals(3, components.datacenterId)
        lease.valid = false
        assertThrows<IllegalStateException> { generator.nextId() }
    }

    @Test
    fun `a minimal lease implementation gets neutral defaults`() {
        val lease = object : WorkerIdLease {
            override val workerId = 1
            override val datacenterId = 2
            override fun close() {}
        }
        assertEquals(0L, lease.fencingToken, "no fencing support")
        assertEquals(true, lease.isValid)
        assertEquals(null, lease.remainingTtlMillis, "the backend cannot expose a ttl")
    }

    private class TestLease(override val workerId: Int = 0, override val datacenterId: Int = 0) : WorkerIdLease {
        var valid = true
        var closeCalls = 0
        override val isValid: Boolean get() = valid
        override fun close() { closeCalls++; valid = false }
    }
}
