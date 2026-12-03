package io.github.dornol.idkit.flake

import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testing.testFlakeIdGenerator
import io.github.dornol.idkit.testing.testSnowflakeIdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

class FlakeIdRangeTest {

    private val snowflake = FlakeIdParser()

    @Test
    fun `bounds at the epoch are zero and the full low-bit mask`() {
        assertEquals(0L, snowflake.minIdAt(Instant.EPOCH))
        // 5 datacenter + 5 worker + 12 sequence bits below the timestamp.
        assertEquals((1L shl 22) - 1, snowflake.maxIdAt(Instant.EPOCH))
    }

    @Test
    fun `bounds encode the slice timestamp with all low bits clear or set`() {
        val at = Instant.parse("2026-12-02T10:15:30.123Z")
        val millis = at.toEpochMilli()
        assertEquals(millis shl 22, snowflake.minIdAt(at))
        assertEquals((millis shl 22) or ((1L shl 22) - 1), snowflake.maxIdAt(at))

        val min = snowflake.decompose(snowflake.minIdAt(at))
        val max = snowflake.decompose(snowflake.maxIdAt(at))
        assertEquals(FlakeComponents(at, 0, 0, 0), min)
        assertEquals(FlakeComponents(at, 31, 31, 4095), max)
    }

    @Test
    fun `every id generated in a millisecond lies inside that millisecond's bounds`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generators = listOf(
            testSnowflakeIdGenerator(clock, workerId = 0, datacenterId = 0),
            testSnowflakeIdGenerator(clock, workerId = 31, datacenterId = 31),
            testSnowflakeIdGenerator(clock, workerId = 17, datacenterId = 3),
        )
        repeat(50) {
            val now = clock.nowInstant()
            val min = snowflake.minIdAt(now)
            val max = snowflake.maxIdAt(now)
            for (generator in generators) {
                repeat(20) {
                    val id = generator.nextId()
                    assertTrue(id in min..max, "id $id outside [$min, $max] at $now")
                    assertTrue(id < snowflake.minIdAt(now.plusMillis(1)), "id must precede the next ms")
                    assertTrue(id > snowflake.maxIdAt(now.minusMillis(1)), "id must follow the previous ms")
                }
            }
            clock.advance(1)
        }
    }

    @Test
    fun `half-open range selects exactly the ids generated in it`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generator = testSnowflakeIdGenerator(clock, workerId = 5, datacenterId = 1)
        val generated = mutableListOf<Pair<Instant, Long>>()
        repeat(100) {
            repeat(3) { generated += clock.nowInstant() to generator.nextId() }
            clock.advance(7)
        }
        val from = Instant.parse("2026-01-01T00:00:00.140Z")
        val to = Instant.parse("2026-01-01T00:00:00.420Z")

        val byTime = generated.filter { (at, _) -> !at.isBefore(from) && at.isBefore(to) }.map { it.second }
        val lower = snowflake.minIdAt(from)
        val upper = snowflake.minIdAt(to)
        val byId = generated.map { it.second }.filter { it >= lower && it < upper }

        assertTrue(byTime.isNotEmpty())
        assertEquals(byTime, byId)
    }

    @Test
    fun `a slice wider than one millisecond includes every instant in it`() {
        val epoch = Instant.parse("2025-01-01T00:00:00Z")
        val parser = FlakeIdParser(timestampBits = 39, datacenterIdBits = 3, workerIdBits = 7, timestampDivisor = 10, epochStart = epoch)

        // 1234 ms after the epoch falls in slice 123, which spans [1230, 1240).
        val inSlice = (1230L..1239L).map { epoch.plusMillis(it) }
        val mins = inSlice.map(parser::minIdAt).toSet()
        val maxs = inSlice.map(parser::maxIdAt).toSet()
        assertEquals(1, mins.size, "every instant in a slice shares one lower bound")
        assertEquals(1, maxs.size, "every instant in a slice shares one upper bound")
        assertEquals(epoch.plusMillis(1230), parser.timestampOf(mins.single()))
        assertEquals(123L, mins.single() ushr (3 + 7 + 14)) // 1 + 39 + 3 + 7 = 50 → 14 sequence bits

        assertTrue(parser.maxIdAt(epoch.plusMillis(1239)) < parser.minIdAt(epoch.plusMillis(1240)))
        assertEquals(parser.maxIdAt(epoch.plusMillis(1239)) + 1, parser.minIdAt(epoch.plusMillis(1240)))
    }

    @Test
    fun `generated ids under a custom divisor and epoch fall inside their slice bounds`() {
        val epoch = Instant.parse("2025-01-01T00:00:00Z")
        val clock = TestClock(epoch.plusMillis(5_000))
        val generator = testFlakeIdGenerator(
            clock,
            timestampBits = 39,
            datacenterIdBits = 3,
            workerIdBits = 7,
            timestampDivisor = 10,
            epochStart = epoch,
            datacenterId = 7,
            workerId = 127,
        )
        val parser = FlakeIdParser.of(generator)
        repeat(200) {
            val now = clock.nowInstant()
            val id = generator.nextId()
            assertTrue(id in parser.minIdAt(now)..parser.maxIdAt(now), "id outside its slice at $now")
            clock.advance(3)
        }
    }

    @Test
    fun `consecutive slices are adjacent with no gap or overlap`() {
        val random = Random(42)
        repeat(500) {
            val millis = random.nextLong(0, 1L shl 40)
            val here = Instant.ofEpochMilli(millis)
            val next = Instant.ofEpochMilli(millis + 1)
            assertEquals(snowflake.maxIdAt(here) + 1, snowflake.minIdAt(next))
        }
    }

    @Test
    fun `sub-millisecond precision is truncated toward the containing millisecond`() {
        val base = Instant.parse("2026-06-01T12:00:00.500Z")
        val withNanos = base.plusNanos(999_999)
        assertEquals(snowflake.minIdAt(base), snowflake.minIdAt(withNanos))
        assertEquals(snowflake.maxIdAt(base), snowflake.maxIdAt(withNanos))
    }

    @Test
    fun `instants before the epoch are rejected`() {
        val epoch = Instant.parse("2025-01-01T00:00:00Z")
        val parser = FlakeIdParser(epochStart = epoch)
        assertEquals(0L, parser.minIdAt(epoch))
        val before = assertThrows<IllegalArgumentException> { parser.minIdAt(epoch.minusMillis(1)) }
        assertTrue(before.message!!.contains("before"), before.message)
        assertThrows<IllegalArgumentException> { parser.maxIdAt(epoch.minusNanos(1)) }
        assertThrows<IllegalArgumentException> { snowflake.minIdAt(Instant.parse("1969-12-31T23:59:59.999Z")) }
    }

    @Test
    fun `the last representable slice is accepted and the next one is rejected`() {
        // 10 timestamp bits, divisor 2: slices 0..1023 cover [0, 2048) ms.
        val parser = FlakeIdParser(timestampBits = 10, datacenterIdBits = 1, workerIdBits = 1, timestampDivisor = 2)
        val last = Instant.ofEpochMilli(2047)
        assertEquals(1023L shl 53, parser.minIdAt(last)) // 1 + 1 + 51 sequence bits below the timestamp
        assertEquals(Long.MAX_VALUE, parser.maxIdAt(last), "the top slice's upper bound is the largest positive Long")
        val beyond = assertThrows<IllegalArgumentException> { parser.minIdAt(Instant.ofEpochMilli(2048)) }
        assertTrue(beyond.message!!.contains("beyond"), beyond.message)
    }

    @Test
    fun `bounds are always non-negative longs`() {
        val parser = FlakeIdParser(timestampBits = 10, datacenterIdBits = 1, workerIdBits = 1)
        for (ms in 0L..1023L) {
            val instant = Instant.ofEpochMilli(ms)
            assertTrue(parser.minIdAt(instant) >= 0)
            assertTrue(parser.maxIdAt(instant) >= parser.minIdAt(instant))
        }
    }

    @Test
    fun `instants outside the millisecond range fail with IllegalArgumentException`() {
        assertThrows<IllegalArgumentException> { snowflake.minIdAt(Instant.MAX) }
        assertThrows<IllegalArgumentException> { snowflake.maxIdAt(Instant.MIN) }
    }

    @Test
    fun `an id borrowed ahead of the clock can land in a later slice than its wall-clock time`() {
        // Documented caveat: in tolerant mode a sequence overflow borrows the next slice, so the
        // id's timestamp — and therefore its range bucket — is ahead of the wall clock.
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val generator = testSnowflakeIdGenerator(clock, clockRegressionTolerance = Duration.ofMillis(10))
        val now = clock.nowInstant()
        val ids = generator.nextIds(4097) // one more than a slice's 4096 sequence values
        assertTrue(ids.dropLast(1).all { it in snowflake.minIdAt(now)..snowflake.maxIdAt(now) })
        val borrowed = ids.last()
        assertTrue(borrowed > snowflake.maxIdAt(now))
        assertTrue(borrowed in snowflake.minIdAt(now.plusMillis(1))..snowflake.maxIdAt(now.plusMillis(1)))
    }
}
