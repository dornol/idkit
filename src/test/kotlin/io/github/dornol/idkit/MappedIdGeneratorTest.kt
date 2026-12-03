package io.github.dornol.idkit

import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MappedIdGeneratorTest {

    @JvmInline
    value class OrderId(val value: Long)

    data class CustomerId(val value: UUID)

    private class CountingGenerator : IdGenerator<Long> {
        private val next = AtomicInteger()
        val batchCalls = AtomicInteger()

        override fun nextId(): Long = next.incrementAndGet().toLong()

        override fun nextIds(count: Int): List<Long> {
            batchCalls.incrementAndGet()
            return List(count) { nextId() }
        }
    }

    @Test
    fun `map wraps every id in a value class`() {
        val generator = SnowflakeIdGenerator(workerId = 1, datacenterId = 1)
        val orderIds: IdGenerator<OrderId> = generator.map(::OrderId)
        val ids = List(1_000) { orderIds.nextId() }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids.map { it.value }.sorted(), ids.map { it.value })
    }

    @Test
    fun `map works with a lambda and a data class`() {
        val customerIds = UuidV7IdGenerator().map { CustomerId(it) }
        assertEquals(7, customerIds.nextId().value.version())
    }

    @Test
    fun `nextIds delegates to the source generator's batch`() {
        val source = CountingGenerator()
        val mapped = source.map(::OrderId)
        assertEquals(listOf(OrderId(1), OrderId(2), OrderId(3)), mapped.nextIds(3))
        assertEquals(1, source.batchCalls.get())
        assertEquals(emptyList<OrderId>(), mapped.nextIds(0))
        assertThrows<IllegalArgumentException> { mapped.nextIds(-1) }
    }

    @Test
    fun `map can be chained`() {
        val source = CountingGenerator()
        val text = source.map { it * 10 }.map { "id-$it" }
        assertEquals("id-10", text.nextId())
        assertEquals(listOf("id-20", "id-30"), text.nextIds(2))
    }

    @Test
    fun `the mapped generator is safe to share across threads`() {
        val mapped = SnowflakeIdGenerator(workerId = 2, datacenterId = 3).map(::OrderId)
        val seen = ConcurrentHashMap.newKeySet<OrderId>()
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) { pool.execute { repeat(2_000) { seen.add(mapped.nextId()) } } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(16_000, seen.size)
    }

    @Test
    fun `an exception from the transform reaches the caller`() {
        val failing = CountingGenerator().map<String> { throw IllegalStateException("boom $it") }
        assertEquals("boom 1", assertThrows<IllegalStateException> { failing.nextId() }.message)
    }
}
