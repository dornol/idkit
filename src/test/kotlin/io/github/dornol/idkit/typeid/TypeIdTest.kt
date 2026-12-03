package io.github.dornol.idkit.typeid

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.IdKitGenerators
import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testutil.collectConcurrently
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

class TypeIdTest {

    companion object {
        /** Valid vectors from the TypeID specification (v0.3, `spec/valid.yml`). */
        @JvmStatic
        fun specValid(): List<Arguments> = listOf(
            Arguments.of("00000000000000000000000000", "", "00000000-0000-0000-0000-000000000000"),
            Arguments.of("00000000000000000000000001", "", "00000000-0000-0000-0000-000000000001"),
            Arguments.of("0000000000000000000000000a", "", "00000000-0000-0000-0000-00000000000a"),
            Arguments.of("0000000000000000000000000g", "", "00000000-0000-0000-0000-000000000010"),
            Arguments.of("00000000000000000000000010", "", "00000000-0000-0000-0000-000000000020"),
            Arguments.of("7zzzzzzzzzzzzzzzzzzzzzzzzz", "", "ffffffff-ffff-ffff-ffff-ffffffffffff"),
            Arguments.of("prefix_0123456789abcdefghjkmnpqrs", "prefix", "0110c853-1d09-52d8-d73e-1194e95b5f19"),
            Arguments.of("prefix_01h455vb4pex5vsknk084sn02q", "prefix", "01890a5d-ac96-774b-bcce-b302099a8057"),
            Arguments.of("pre_fix_00000000000000000000000000", "pre_fix", "00000000-0000-0000-0000-000000000000"),
        )
    }

    @ParameterizedTest
    @MethodSource("specValid")
    fun `spec valid vectors decode and encode`(typeId: String, prefix: String, uuid: String) {
        assertTrue(TypeIdParser.isValid(typeId))
        assertEquals(TypeIdComponents(prefix, UUID.fromString(uuid)), TypeIdParser.decompose(typeId))
        assertEquals(prefix, TypeIdParser.prefixOf(typeId))
        assertEquals(UUID.fromString(uuid), TypeIdParser.uuidOf(typeId))
        assertEquals(typeId, TypeIdParser.encode(prefix, UUID.fromString(uuid)))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",                                                     // empty
            "PREFIX_00000000000000000000000000",                    // uppercase prefix
            "12345_00000000000000000000000000",                     // digits in prefix
            "pre.fix_00000000000000000000000000",                   // punctuation in prefix
            "préfix_00000000000000000000000000",                    // non-ASCII prefix
            "  prefix_00000000000000000000000000",                  // spaces
            "_00000000000000000000000000",                          // separator without prefix
            "_",                                                    // separator only
            "prefix_",                                              // missing suffix
            "_prefix_00000000000000000000000000",                   // prefix starting with '_'
            "prefix__00000000000000000000000000",                   // prefix ending with '_'
            "prefix_1234567890123456789012345",                     // suffix too short
            "prefix_123456789012345678901234567",                   // suffix too long
            "prefix_00000000000000000000000000 ",                   // trailing space
            "prefix_ooooooiiiiiiuuuuuuulllll",                      // excluded letters
            "prefix_i0000000000000000000000000",                    // excluded letter
            "prefix_8zzzzzzzzzzzzzzzzzzzzzzzzz",                    // more than 128 bits
            "prefix_0000000000000000000000000-",                    // hyphen
            "prefix_0123456789ABCDEFGHJKMNPQRS",                    // uppercase suffix
            "prefix_0123456789abcdefghjkmnpqrS",                    // one uppercase character
            "prefix-00000000000000000000000000",                    // wrong separator
        ],
    )
    fun `spec invalid vectors are rejected`(typeId: String) {
        assertFalse(TypeIdParser.isValid(typeId), typeId)
        assertThrows<IllegalArgumentException> { TypeIdParser.decompose(typeId) }
    }

    @Test
    fun `prefix length is limited to 63 characters`() {
        val longest = "a".repeat(63)
        assertTrue(TypeIdParser.isValidPrefix(longest))
        assertTrue(TypeIdParser.isValid("${longest}_00000000000000000000000000"))
        assertFalse(TypeIdParser.isValidPrefix("a".repeat(64)))
        assertFalse(TypeIdParser.isValid("${"a".repeat(64)}_00000000000000000000000000"))
    }

    @Test
    fun `prefix validation follows the spec grammar`() {
        listOf("", "a", "user", "pre_fix", "a_b_c", "a__b").forEach { assertTrue(TypeIdParser.isValidPrefix(it), it) }
        listOf("_", "_a", "a_", "A", "user1", "us-er", "ü", " a").forEach { assertFalse(TypeIdParser.isValidPrefix(it), it) }
    }

    @Test
    fun `encode rejects an invalid prefix`() {
        val error = assertThrows<IllegalArgumentException> { TypeIdParser.encode("User", UUID(0, 0)) }
        assertTrue("User" in error.message!!)
    }

    @Test
    fun `random UUIDs round-trip for empty and non-empty prefixes`() {
        val random = Random(11)
        repeat(2_000) {
            val uuid = UUID(random.nextLong(), random.nextLong())
            listOf("", "user", "org_member").forEach { prefix ->
                val typeId = TypeIdParser.encode(prefix, uuid)
                assertEquals(if (prefix.isEmpty()) 26 else prefix.length + 27, typeId.length)
                assertEquals(TypeIdComponents(prefix, uuid), TypeIdParser.decompose(typeId))
            }
        }
    }

    @Test
    fun `generator emits valid TypeIDs carrying UUID v7 timestamps`() {
        val clock = TestClock(Instant.parse("2026-12-03T10:15:30.789Z"))
        val generator = TypeIdGenerator("user", UuidV7IdGenerator(clock = clock))
        val id = generator.nextId()
        assertTrue(id.startsWith("user_"), id)
        assertEquals(31, id.length)
        assertTrue(TypeIdParser.isValid(id))
        assertEquals("user", TypeIdParser.prefixOf(id))
        assertEquals(clock.instant(), TypeIdParser.timestampOf(id))
        assertEquals(7, TypeIdParser.uuidOf(id).version())
    }

    @Test
    fun `generator with an empty prefix emits bare suffixes`() {
        val id = TypeIdGenerator("").nextId()
        assertEquals(26, id.length)
        assertFalse('_' in id)
        assertEquals("", TypeIdParser.prefixOf(id))
    }

    @Test
    fun `generator rejects an invalid prefix`() {
        listOf("User", "user_", "a".repeat(64), "9lives").forEach { prefix ->
            assertThrows<IllegalArgumentException>(prefix) { TypeIdGenerator(prefix) }
        }
    }

    @Test
    fun `ids from one generator sort in generation order across milliseconds`() {
        val clock = TestClock(1_700_000_000_000L)
        val generator = TypeIdGenerator("order", UuidV7IdGenerator(clock = clock))
        val ids = (0 until 2_000).map {
            if (it % 50 == 0) clock.set(clock.millis() + Random.nextLong(1, 10_000))
            generator.nextId()
        }
        assertEquals(ids, ids.sorted())
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `nextIds delegates the batch and keeps order and uniqueness`() {
        var batched = 0
        val uuids = object : IdGenerator<UUID> {
            private val delegate = UuidV7IdGenerator()
            override fun nextId(): UUID = delegate.nextId()
            override fun nextIds(count: Int): List<UUID> {
                batched++
                return delegate.nextIds(count)
            }
        }
        val generator = TypeIdGenerator("evt", uuids)
        val ids = generator.nextIds(1_000)
        assertEquals(1, batched)
        assertEquals(1_000, ids.toSet().size)
        assertEquals(ids, ids.sorted())
        assertTrue(ids.all { TypeIdParser.isValid(it) && it.startsWith("evt_") })
        assertEquals(emptyList<String>(), generator.nextIds(0))
        assertThrows<IllegalArgumentException> { generator.nextIds(-1) }
    }

    @Test
    fun `concurrent generation yields unique ids`() {
        val generator = TypeIdGenerator("user")
        val ids = collectConcurrently(threads = 8, perThread = 5_000) { generator.nextId() }
        assertEquals(40_000, ids.toSet().size)
    }

    @Test
    fun `range bounds enclose every id of the millisecond`() {
        val instant = Instant.parse("2026-12-03T00:00:00.042Z")
        val clock = TestClock(instant)
        val generator = TypeIdGenerator("user", UuidV7IdGenerator(clock = clock))
        val min = TypeIdParser.minIdAt("user", instant)
        val max = TypeIdParser.maxIdAt("user", instant)
        repeat(500) {
            val id = generator.nextId()
            assertTrue(id >= min && id <= max, "$min <= $id <= $max")
        }
        assertTrue(TypeIdParser.maxIdAt("user", instant.minusMillis(1)) < min)
        assertTrue(TypeIdParser.minIdAt("user", instant.plusMillis(1)) > max)
        assertEquals(instant, TypeIdParser.timestampOf(min))
        assertEquals(instant, TypeIdParser.timestampOf(max))
    }

    @Test
    fun `timestampOf requires a UUID v7`() {
        assertThrows<IllegalArgumentException> { TypeIdParser.timestampOf("user_00000000000000000000000000") }
    }

    @Test
    fun `the suffix uses the ULID bit layout in lowercase`() {
        val uuid = UuidV7IdGenerator().nextId()
        val suffix = TypeIdParser.encode("", uuid)
        assertEquals(io.github.dornol.idkit.ulid.UlidParser.fromUuid(uuid).lowercase(), suffix)
    }

    @Test
    fun `IdKitGenerators exposes a TypeID factory`() {
        val generator = IdKitGenerators.typeId("user")
        assertEquals("user", generator.prefix)
        assertTrue(TypeIdParser.isValid(generator.nextId()))
    }
}
