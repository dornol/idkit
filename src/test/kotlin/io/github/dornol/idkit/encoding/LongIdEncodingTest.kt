package io.github.dornol.idkit.encoding

import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.SplittableRandom

class LongIdEncodingTest {

    @Test
    fun `BASE62 matches reference vectors`() {
        val base62 = LongIdEncoding.BASE62
        assertEquals("00000000000", base62.encode(0))
        assertEquals("0000000000z", base62.encode(61))
        assertEquals("00000000010", base62.encode(62))
        assertEquals("2CbX9r519d2", base62.encode(1849239127311806464L))
        assertEquals("AzL8n0Y58m7", base62.encode(Long.MAX_VALUE))
        assertEquals("AzL8n0Y58m8", base62.encode(Long.MIN_VALUE))
        assertEquals("LygHa16AHYF", base62.encode(-1L))
    }

    @Test
    fun `CROCKFORD_BASE32 matches reference vectors`() {
        val base32 = LongIdEncoding.CROCKFORD_BASE32
        assertEquals("0000000000000", base32.encode(0))
        assertEquals("000000000001X", base32.encode(61))
        assertEquals("1KAEH6142RW00", base32.encode(1849239127311806464L))
        assertEquals("7ZZZZZZZZZZZZ", base32.encode(Long.MAX_VALUE))
        assertEquals("8000000000000", base32.encode(Long.MIN_VALUE))
        assertEquals("FZZZZZZZZZZZZ", base32.encode(-1L))
    }

    @ParameterizedTest
    @EnumSource(LongIdEncoding::class)
    fun `every value round-trips with a fixed length`(encoding: LongIdEncoding) {
        val random = SplittableRandom(42)
        val values = listOf(0L, 1L, -1L, Long.MAX_VALUE, Long.MIN_VALUE) + List(10_000) { random.nextLong() }
        for (value in values) {
            val text = encoding.encode(value)
            assertEquals(encoding.length, text.length, text)
            assertTrue(encoding.isValid(text), text)
            assertEquals(value, encoding.decode(text), text)
        }
    }

    @ParameterizedTest
    @EnumSource(LongIdEncoding::class)
    fun `non-negative values sort lexicographically in numeric order`(encoding: LongIdEncoding) {
        val random = SplittableRandom(7)
        val values = List(5_000) { random.nextLong(0, Long.MAX_VALUE) } + listOf(0L, 1L, Long.MAX_VALUE)
        val byText = values.sortedBy { encoding.encode(it) }
        assertEquals(values.sorted(), byText)
    }

    @ParameterizedTest
    @EnumSource(LongIdEncoding::class)
    fun `snowflake ids keep generation order`(encoding: LongIdEncoding) {
        val generator = SnowflakeIdGenerator(workerId = 1, datacenterId = 1)
        val texts = List(2_000) { encoding.encode(generator.nextId()) }
        assertEquals(texts.sorted(), texts)
    }

    @ParameterizedTest
    @EnumSource(LongIdEncoding::class)
    fun `negative values sort after positive ones`(encoding: LongIdEncoding) {
        assertTrue(encoding.encode(Long.MAX_VALUE) < encoding.encode(Long.MIN_VALUE))
        assertTrue(encoding.encode(Long.MIN_VALUE) < encoding.encode(-1L))
    }

    @ParameterizedTest
    @EnumSource(LongIdEncoding::class)
    fun `rejects a wrong length`(encoding: LongIdEncoding) {
        val valid = encoding.encode(12345L)
        assertFalse(encoding.isValid(""))
        assertFalse(encoding.isValid(valid.drop(1)))
        assertFalse(encoding.isValid(valid + "0"))
        assertThrows<IllegalArgumentException> { encoding.decode(valid.drop(1)) }
    }

    @ParameterizedTest
    @EnumSource(LongIdEncoding::class)
    fun `rejects characters outside the alphabet`(encoding: LongIdEncoding) {
        val valid = encoding.encode(12345L)
        for (bad in listOf('-', '_', ' ', '!', 'é', '０', '\u0000')) {
            val text = bad + valid.drop(1)
            assertFalse(encoding.isValid(text), text)
            assertThrows<IllegalArgumentException> { encoding.decode(text) }
        }
    }

    @Test
    fun `BASE62 rejects values above 64 bits`() {
        val base62 = LongIdEncoding.BASE62
        assertFalse(base62.isValid("LygHa16AHYG"))
        assertFalse(base62.isValid("LygHa16AHZ0"))
        assertFalse(base62.isValid("M0000000000"))
        assertFalse(base62.isValid("zzzzzzzzzzz"))
        assertTrue(base62.isValid("LygHa16AHYE"))
        val failure = assertThrows<IllegalArgumentException> { base62.decode("zzzzzzzzzzz") }
        assertTrue(failure.message!!.contains("LygHa16AHYF"), failure.message)
    }

    @Test
    fun `BASE62 is case-sensitive`() {
        val base62 = LongIdEncoding.BASE62
        assertEquals(10L, base62.decode("0000000000A"))
        assertEquals(36L, base62.decode("0000000000a"))
    }

    @Test
    fun `CROCKFORD_BASE32 rejects values above 64 bits`() {
        val base32 = LongIdEncoding.CROCKFORD_BASE32
        assertFalse(base32.isValid("G000000000000"))
        assertFalse(base32.isValid("ZZZZZZZZZZZZZ"))
        assertTrue(base32.isValid("FZZZZZZZZZZZZ"))
    }

    @Test
    fun `CROCKFORD_BASE32 decodes lowercase and rejects ambiguous letters`() {
        val base32 = LongIdEncoding.CROCKFORD_BASE32
        val id = 1849239127311806464L
        assertEquals(id, base32.decode("1kaeh6142rw00"))
        assertEquals(id, base32.decode("1KaEh6142rW00"))
        for (ambiguous in "ILOUilou") {
            assertFalse(base32.isValid("000000000000$ambiguous"), ambiguous.toString())
        }
    }

    @Test
    fun `decode accepts any CharSequence`() {
        val text = StringBuilder(LongIdEncoding.BASE62.encode(99L))
        assertEquals(99L, LongIdEncoding.BASE62.decode(text))
    }
}
