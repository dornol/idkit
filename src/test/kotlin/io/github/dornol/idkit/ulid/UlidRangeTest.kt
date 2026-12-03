package io.github.dornol.idkit.ulid

import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testing.testUlidIdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import kotlin.random.Random

class UlidRangeTest {

    @Test
    fun `bounds are the timestamp followed by all-zero or all-Z randomness`() {
        val at = Instant.parse("2026-12-02T10:15:30.123Z")
        val min = UlidParser.minIdAt(at)
        val max = UlidParser.maxIdAt(at)
        assertEquals(26, min.length)
        assertEquals(min.substring(0, 10), max.substring(0, 10))
        assertEquals("0000000000000000", min.substring(10))
        assertEquals("ZZZZZZZZZZZZZZZZ", max.substring(10))
        assertEquals(at, UlidParser.timestampOf(min))
        assertEquals(at, UlidParser.timestampOf(max))
        assertTrue(UlidParser.isValid(min))
        assertTrue(UlidParser.isValid(max))
    }

    @Test
    fun `binary forms of the bounds have zero and all-one randomness bytes`() {
        val at = Instant.ofEpochMilli(0x0123456789ABL)
        val min = UlidParser.toBytes(UlidParser.minIdAt(at))
        val max = UlidParser.toBytes(UlidParser.maxIdAt(at))
        val tsBytes = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte())
        assertEquals(tsBytes.toList(), min.take(6))
        assertEquals(tsBytes.toList(), max.take(6))
        assertTrue(min.drop(6).all { it == 0.toByte() })
        assertTrue(max.drop(6).all { it == 0xFF.toByte() })
    }

    @Test
    fun `the epoch and the last 48-bit millisecond are the outermost valid bounds`() {
        assertEquals("00000000000000000000000000", UlidParser.minIdAt(Instant.EPOCH))
        val last = Instant.ofEpochMilli((1L shl 48) - 1)
        assertEquals("7ZZZZZZZZZZZZZZZZZZZZZZZZZ", UlidParser.maxIdAt(last))
        assertThrows<IllegalArgumentException> { UlidParser.minIdAt(last.plusMillis(1)) }
        assertThrows<IllegalArgumentException> { UlidParser.maxIdAt(Instant.EPOCH.minusMillis(1)) }
        assertThrows<IllegalArgumentException> { UlidParser.minIdAt(Instant.MAX) }
        assertThrows<IllegalArgumentException> { UlidParser.minIdAt(Instant.MIN) }
    }

    @Test
    fun `every generated ULID sorts inside its millisecond's bounds and outside its neighbours'`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generator = testUlidIdGenerator(clock)
        repeat(100) {
            val now = clock.nowInstant()
            val min = UlidParser.minIdAt(now)
            val max = UlidParser.maxIdAt(now)
            repeat(10) {
                val id = generator.nextId()
                assertTrue(id >= min && id <= max, "$id outside [$min, $max]")
                assertTrue(id < UlidParser.minIdAt(now.plusMillis(1)))
                assertTrue(id > UlidParser.maxIdAt(now.minusMillis(1)))
            }
            clock.advance(1)
        }
    }

    @Test
    fun `half-open string range selects exactly the ULIDs generated in it`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generator = testUlidIdGenerator(clock)
        val generated = mutableListOf<Pair<Instant, String>>()
        repeat(100) {
            repeat(3) { generated += clock.nowInstant() to generator.nextId() }
            clock.advance(5)
        }
        val from = Instant.parse("2026-01-01T00:00:00.100Z")
        val to = Instant.parse("2026-01-01T00:00:00.333Z")
        val byTime = generated.filter { (at, _) -> !at.isBefore(from) && at.isBefore(to) }.map { it.second }
        val lower = UlidParser.minIdAt(from)
        val upper = UlidParser.minIdAt(to)
        val byId = generated.map { it.second }.filter { it >= lower && it < upper }
        assertTrue(byTime.isNotEmpty())
        assertEquals(byTime, byId)
    }

    @Test
    fun `max of one millisecond immediately precedes min of the next`() {
        val random = Random(7)
        repeat(500) {
            val millis = random.nextLong(0, (1L shl 48) - 1)
            val max = UlidParser.maxIdAt(Instant.ofEpochMilli(millis))
            val nextMin = UlidParser.minIdAt(Instant.ofEpochMilli(millis + 1))
            assertTrue(max < nextMin)
            // As 128-bit integers they are consecutive.
            val maxBytes = UlidParser.toBytes(max)
            val nextBytes = UlidParser.toBytes(nextMin)
            assertEquals(
                java.math.BigInteger(1, maxBytes).add(java.math.BigInteger.ONE),
                java.math.BigInteger(1, nextBytes),
            )
        }
    }

    @Test
    fun `sub-millisecond precision is truncated`() {
        val base = Instant.parse("2026-06-01T12:00:00.500Z")
        assertEquals(UlidParser.minIdAt(base), UlidParser.minIdAt(base.plusNanos(999_999)))
        assertEquals(UlidParser.maxIdAt(base), UlidParser.maxIdAt(base.plusNanos(1)))
    }
}
