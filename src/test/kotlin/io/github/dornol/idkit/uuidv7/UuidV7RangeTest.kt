package io.github.dornol.idkit.uuidv7

import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testing.testUuidV7IdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

class UuidV7RangeTest {

    /** Unsigned 128-bit value of the UUID's 16 bytes — the order PostgreSQL `uuid` and BINARY(16) use. */
    private fun UUID.unsigned(): BigInteger =
        BigInteger(1, ByteBuffer.allocate(16).putLong(mostSignificantBits).putLong(leastSignificantBits).array())

    @Test
    fun `bounds are valid v7 UUIDs with minimal and maximal non-timestamp bits`() {
        val at = Instant.parse("2026-12-02T10:15:30.123Z")
        val min = UuidV7Parser.minIdAt(at)
        val max = UuidV7Parser.maxIdAt(at)
        for (bound in listOf(min, max)) {
            assertEquals(7, bound.version())
            assertEquals(2, bound.variant())
            assertTrue(UuidV7Parser.isValid(bound))
            assertTrue(UuidV7Parser.isValid(bound.toString()))
            assertEquals(at, UuidV7Parser.timestampOf(bound))
        }
        assertEquals(0L, UuidV7Parser.counterOf(min))
        assertEquals(0L, UuidV7Parser.randomBitsOf(min))
        assertEquals(0xFFFL, UuidV7Parser.counterOf(max))
        assertEquals(0x3FFFFFFFFFFFFFFFL, UuidV7Parser.randomBitsOf(max))
    }

    @Test
    fun `canonical text of the bounds`() {
        val at = Instant.ofEpochMilli(0x0123456789ABL)
        assertEquals("01234567-89ab-7000-8000-000000000000", UuidV7Parser.minIdAt(at).toString())
        assertEquals("01234567-89ab-7fff-bfff-ffffffffffff", UuidV7Parser.maxIdAt(at).toString())
        assertEquals("00000000-0000-7000-8000-000000000000", UuidV7Parser.minIdAt(Instant.EPOCH).toString())
        assertEquals(
            "ffffffff-ffff-7fff-bfff-ffffffffffff",
            UuidV7Parser.maxIdAt(Instant.ofEpochMilli((1L shl 48) - 1)).toString(),
        )
    }

    @Test
    fun `instants outside the 48-bit range are rejected`() {
        assertThrows<IllegalArgumentException> { UuidV7Parser.minIdAt(Instant.ofEpochMilli(1L shl 48)) }
        assertThrows<IllegalArgumentException> { UuidV7Parser.maxIdAt(Instant.EPOCH.minusMillis(1)) }
        assertThrows<IllegalArgumentException> { UuidV7Parser.minIdAt(Instant.MAX) }
        assertThrows<IllegalArgumentException> { UuidV7Parser.maxIdAt(Instant.MIN) }
    }

    @Test
    fun `every generated id lies inside its millisecond's bounds in both byte and UUID order`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generators = listOf(
            testUuidV7IdGenerator(clock),
            UuidV7IdGenerator(counterMode = UuidV7CounterMode.RANDOM, clock = clock),
        )
        repeat(100) {
            val now = clock.nowInstant()
            val min = UuidV7Parser.minIdAt(now)
            val max = UuidV7Parser.maxIdAt(now)
            for (generator in generators) {
                repeat(10) {
                    val id = generator.nextId()
                    assertTrue(id.unsigned() in min.unsigned()..max.unsigned(), "$id outside [$min, $max]")
                    assertTrue(id >= min && id <= max, "UUID.compareTo must agree with byte order for v7")
                    assertTrue(id.unsigned() < UuidV7Parser.minIdAt(now.plusMillis(1)).unsigned())
                    assertTrue(id.unsigned() > UuidV7Parser.maxIdAt(now.minusMillis(1)).unsigned())
                }
            }
            clock.advance(1)
        }
    }

    @Test
    fun `half-open range selects exactly the ids generated in it`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generator = testUuidV7IdGenerator(clock)
        val generated = mutableListOf<Pair<Instant, UUID>>()
        repeat(100) {
            repeat(3) { generated += clock.nowInstant() to generator.nextId() }
            clock.advance(4)
        }
        val from = Instant.parse("2026-01-01T00:00:00.050Z")
        val to = Instant.parse("2026-01-01T00:00:00.201Z")
        val byTime = generated.filter { (at, _) -> !at.isBefore(from) && at.isBefore(to) }.map { it.second }
        val lower = UuidV7Parser.minIdAt(from)
        val upper = UuidV7Parser.minIdAt(to)
        val byId = generated.map { it.second }.filter { it >= lower && it < upper }
        assertTrue(byTime.isNotEmpty())
        assertEquals(byTime, byId)
    }

    @Test
    fun `bounds of adjacent milliseconds are ordered without overlap`() {
        val random = Random(11)
        repeat(500) {
            val millis = random.nextLong(0, (1L shl 47) - 1) // keep within the signed-compare-safe range
            val max = UuidV7Parser.maxIdAt(Instant.ofEpochMilli(millis))
            val nextMin = UuidV7Parser.minIdAt(Instant.ofEpochMilli(millis + 1))
            assertTrue(max < nextMin)
            assertTrue(max.unsigned() < nextMin.unsigned())
        }
    }

    @Test
    fun `byte order still holds for timestamps whose top bit is set`() {
        // From 2^47 ms (year 6429) the signed UUID.compareTo diverges; byte order does not.
        val late = Instant.ofEpochMilli(1L shl 47)
        val before = Instant.ofEpochMilli((1L shl 47) - 1)
        assertTrue(UuidV7Parser.maxIdAt(before).unsigned() < UuidV7Parser.minIdAt(late).unsigned())
    }

    @Test
    fun `sub-millisecond precision is truncated`() {
        val base = Instant.parse("2026-06-01T12:00:00.500Z")
        assertEquals(UuidV7Parser.minIdAt(base), UuidV7Parser.minIdAt(base.plusNanos(999_999)))
        assertEquals(UuidV7Parser.maxIdAt(base), UuidV7Parser.maxIdAt(base.plusNanos(1)))
    }
}
