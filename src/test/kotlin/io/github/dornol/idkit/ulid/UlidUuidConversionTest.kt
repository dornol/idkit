package io.github.dornol.idkit.ulid

import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7Parser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

class UlidUuidConversionTest {

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun UUID.hex() = toString().replace("-", "")

    @Test
    fun `fixed vectors map the extreme values`() {
        assertEquals(UUID(0L, 0L), UlidParser.toUuid("00000000000000000000000000"))
        assertEquals(UUID(-1L, -1L), UlidParser.toUuid("7ZZZZZZZZZZZZZZZZZZZZZZZZZ"))
        assertEquals("00000000000000000000000000", UlidParser.fromUuid(UUID(0L, 0L)))
        assertEquals("7ZZZZZZZZZZZZZZZZZZZZZZZZZ", UlidParser.fromUuid(UUID(-1L, -1L)))
    }

    @Test
    fun `the UUID holds the same 128 bits as the binary form`() {
        val generator = UlidIdGenerator()
        repeat(1_000) {
            val ulid = generator.nextId()
            assertEquals(UlidParser.toBytes(ulid).hex(), UlidParser.toUuid(ulid).hex(), ulid)
        }
    }

    @Test
    fun `a known ULID converts to the expected UUID`() {
        // 01ARZ3NDEKTSV4RRFFQ69G5FAV: timestamp 1469922850259 (0x01563E3AB5D3), the ULID spec's example.
        val uuid = UlidParser.toUuid("01ARZ3NDEKTSV4RRFFQ69G5FAV")
        assertEquals(UUID.fromString("01563e3a-b5d3-d676-4c61-efb99302bd5b"), uuid)
        assertEquals(1469922850259L, uuid.mostSignificantBits ushr 16)
    }

    @Test
    fun `ULID to UUID and back returns the canonical ULID`() {
        val generator = UlidIdGenerator()
        repeat(1_000) {
            val ulid = generator.nextId()
            assertEquals(ulid, UlidParser.fromUuid(UlidParser.toUuid(ulid)))
        }
    }

    @Test
    fun `every UUID round-trips through a valid ULID`() {
        val random = Random(42)
        val samples = List(2_000) { UUID(random.nextLong(), random.nextLong()) } +
                listOf(UUID(Long.MIN_VALUE, 0L), UUID(Long.MAX_VALUE, Long.MIN_VALUE), UUID(0L, -1L), UUID(0xFFFFL, 1L))
        samples.forEach { uuid ->
            val ulid = UlidParser.fromUuid(uuid)
            assertTrue(UlidParser.isValid(ulid), "$uuid -> $ulid")
            assertEquals(26, ulid.length)
            assertEquals(uuid, UlidParser.toUuid(ulid))
        }
    }

    @Test
    fun `case variants convert to the same UUID`() {
        val ulid = UlidIdGenerator().nextId()
        val expected = UlidParser.toUuid(ulid)
        assertEquals(expected, UlidParser.toUuid(ulid.lowercase()))
        assertEquals(expected, UlidParser.toUuid(ulid.mapIndexed { i, c -> if (i % 2 == 0) c.lowercaseChar() else c }.joinToString("")))
    }

    @Test
    fun `the timestamp survives the conversion in both directions`() {
        val clock = TestClock(Instant.parse("2026-12-03T10:15:30.123Z"))
        val ulid = UlidIdGenerator(clock = clock).nextId()
        val uuid = UlidParser.toUuid(ulid)
        assertEquals(clock.millis(), uuid.mostSignificantBits ushr 16)
        assertEquals(UlidParser.timestampOf(ulid), UlidParser.timestampOf(UlidParser.fromUuid(uuid)))
    }

    @Test
    fun `a UUID v7 becomes a ULID with the same timestamp`() {
        val clock = TestClock(Instant.parse("2026-12-03T10:15:30.456Z"))
        val uuidV7 = UuidV7IdGenerator(clock = clock).nextId()
        val ulid = UlidParser.fromUuid(uuidV7)
        assertEquals(UuidV7Parser.timestampOf(uuidV7), UlidParser.timestampOf(ulid))
        assertEquals(uuidV7, UlidParser.toUuid(ulid))
    }

    @Test
    fun `unsigned byte order of the UUIDs matches ULID order`() {
        // PostgreSQL compares uuid values as unsigned bytes; ULID order must survive that.
        val clock = TestClock(1_700_000_000_000L)
        val generator = UlidIdGenerator(clock = clock)
        val ulids = (0 until 500).map {
            if (it % 7 == 0) clock.set(clock.millis() + Random.nextLong(1, 1_000_000))
            generator.nextId()
        }
        val unsignedOrder = Comparator<UUID> { a, b ->
            val high = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits)
            if (high != 0) high else java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits)
        }
        val byUuid = ulids.shuffled(Random(7)).sortedWith(compareBy(unsignedOrder) { UlidParser.toUuid(it) })
        assertEquals(ulids, byUuid)
        assertEquals(ulids.sorted(), ulids)
    }

    @Test
    fun `range bounds convert to UUID bounds that enclose the millisecond`() {
        val instant = Instant.parse("2026-12-03T00:00:00.007Z")
        val low = UlidParser.toUuid(UlidParser.minIdAt(instant))
        val high = UlidParser.toUuid(UlidParser.maxIdAt(instant))
        assertEquals(UUID(instant.toEpochMilli() shl 16, 0L), low)
        assertEquals(UUID((instant.toEpochMilli() shl 16) or 0xFFFFL, -1L), high)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "01ARZ3NDEKTSV4RRFFQ69G5FA", "01ARZ3NDEKTSV4RRFFQ69G5FAVX", "01ARZ3NDEKTSV4RRFFQ69G5FAU", "81ARZ3NDEKTSV4RRFFQ69G5FAV"])
    fun `toUuid rejects malformed ULIDs`(invalid: String) {
        assertThrows<IllegalArgumentException> { UlidParser.toUuid(invalid) }
    }
}
