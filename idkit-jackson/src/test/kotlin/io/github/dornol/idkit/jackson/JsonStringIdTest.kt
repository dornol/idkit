package io.github.dornol.idkit.jackson

import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testing.testSnowflakeIdGenerator
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class JsonStringIdTest {

    private val mapper: ObjectMapper = JsonMapper.builder().addModule(IdKitJacksonModule()).build()

    class FieldAnnotated {
        @field:JsonStringId
        var id: Long = 0
        var count: Long = 0
    }

    class GetterAnnotated {
        @get:JsonStringId
        var id: Long? = null
    }

    class SetterAnnotated {
        @set:JsonStringId
        var id: Long? = null
    }

    class Nullable {
        @field:JsonStringId
        var id: Long? = null
    }

    class Renamed {
        @field:JsonStringId
        @field:JsonProperty("order_id")
        var id: Long = 0
    }

    class Containers {
        @field:JsonStringId
        var list: List<Long?> = emptyList()

        @field:JsonStringId
        var set: Set<Long> = emptySet()

        @field:JsonStringId
        var boxedArray: Array<Long> = emptyArray()

        @field:JsonStringId
        var primitiveArray: LongArray = LongArray(0)

        @field:JsonStringId
        var map: Map<String, Long> = emptyMap()

        var plainList: List<Long> = emptyList()
    }

    class NonEmptyArray {
        @field:JsonStringId
        @field:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        var ids: LongArray = LongArray(0)
    }

    class OnString {
        @field:JsonStringId
        var id: String = "x"
    }

    class OnStringList {
        @field:JsonStringId
        var ids: List<String> = listOf("x")
    }

    class OnNestedList {
        @field:JsonStringId
        var ids: List<List<Long>> = listOf(listOf(1L))
    }

    class OnInt {
        @field:JsonStringId
        var id: Int = 1
    }

    // --- serialization ---------------------------------------------------------------------------

    @Test
    fun `annotated long is written as a string while other longs stay numbers`() {
        val value = FieldAnnotated().apply { id = 1846082910928265216; count = 3 }
        assertJson("""{"id":"1846082910928265216","count":3}""", mapper.writeValueAsString(value))
    }

    @Test
    fun `a real snowflake id keeps every digit, which a JavaScript number would not`() {
        // A fixed clock keeps both ids in one millisecond, so the second has sequence 1 and a set
        // low bit — the part a double drops (sequence 0 can happen to be exactly representable).
        val generator = testSnowflakeIdGenerator(TestClock(Instant.parse("2026-12-02T00:00:00Z")), workerId = 31, datacenterId = 31)
        val id = generator.nextIds(2).last()
        assertTrue(id > (1L shl 53), "a current snowflake id is beyond 2^53")
        assertNotEquals(id, id.toDouble().toLong(), "a double cannot hold this id exactly")

        val json = mapper.writeValueAsString(FieldAnnotated().apply { this.id = id })
        assertTrue(json.contains("\"id\":\"$id\""), json)
        assertEquals(id, mapper.readValue(json, FieldAnnotated::class.java).id)
    }

    @Test
    fun `the annotation works on the field, the getter, or the setter`() {
        assertJson("""{"id":"7"}""", mapper.writeValueAsString(GetterAnnotated().apply { id = 7 }))
        assertEquals(7L, mapper.readValue("""{"id":"7"}""", GetterAnnotated::class.java).id)

        // Jackson merges the annotations of a property's field, getter, and setter.
        assertJson("""{"id":"7"}""", mapper.writeValueAsString(SetterAnnotated().apply { id = 7 }))
        assertEquals(7L, mapper.readValue("""{"id":"7"}""", SetterAnnotated::class.java).id)
    }

    @Test
    fun `renamed properties keep the string representation`() {
        val json = mapper.writeValueAsString(Renamed().apply { id = Long.MAX_VALUE })
        assertJson("""{"order_id":"9223372036854775807"}""", json)
        assertEquals(Long.MAX_VALUE, mapper.readValue(json, Renamed::class.java).id)
    }

    @Test
    fun `null stays null`() {
        assertEquals("""{"id":null}""", mapper.writeValueAsString(Nullable()))
        assertNull(mapper.readValue("""{"id":null}""", Nullable::class.java).id)
    }

    @Test
    fun `extreme values round-trip`() {
        for (value in listOf(Long.MIN_VALUE, -1L, 0L, 1L, (1L shl 53) + 1, Long.MAX_VALUE)) {
            val json = mapper.writeValueAsString(FieldAnnotated().apply { id = value })
            assertEquals("\"$value\"", Regex("\"id\":(\"[^\"]*\")").find(json)!!.groupValues[1])
            assertEquals(value, mapper.readValue(json, FieldAnnotated::class.java).id)
        }
    }

    // --- deserialization -------------------------------------------------------------------------

    @Test
    fun `reading accepts both a JSON number and a decimal string`() {
        assertEquals(42L, mapper.readValue("""{"id":42}""", FieldAnnotated::class.java).id)
        assertEquals(42L, mapper.readValue("""{"id":"42"}""", FieldAnnotated::class.java).id)
        assertEquals(-42L, mapper.readValue("""{"id":"-42"}""", FieldAnnotated::class.java).id)
        assertEquals(0L, mapper.readValue("""{"id":"0"}""", FieldAnnotated::class.java).id)
        assertEquals(Long.MIN_VALUE, mapper.readValue("""{"id":"-9223372036854775808"}""", FieldAnnotated::class.java).id)
    }

    @Test
    fun `non-canonical or out-of-range input is rejected`() {
        val rejected = listOf(
            "\"1.5\"", "1.5", "1e3", "\"\"", "\" 1\"", "\"1 \"", "\"+1\"", "\"01\"", "\"-0\"", "\"0x10\"",
            "\"9223372036854775808\"", "\"-9223372036854775809\"", "9223372036854775808",
            "\"12345678901234567890\"", "true", "{}", "[]", "\"abc\"",
        )
        for (raw in rejected) {
            assertThrows<MismatchedInputException>("$raw must be rejected") {
                mapper.readValue("""{"id":$raw}""", FieldAnnotated::class.java)
            }
        }
    }

    @Test
    fun `strings are accepted even when the mapper disables scalar coercion`() {
        val strict = JsonMapper.builder()
            .addModule(IdKitJacksonModule())
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build()
        assertEquals(5L, strict.readValue("""{"id":"5","count":1}""", FieldAnnotated::class.java).id)
        // Control: the unannotated property follows the mapper's (strict) coercion rules.
        assertThrows<MismatchedInputException> {
            strict.readValue("""{"id":"5","count":"1"}""", FieldAnnotated::class.java)
        }
    }

    @Test
    fun `null into a primitive long follows FAIL_ON_NULL_FOR_PRIMITIVES`() {
        // Enabled by default in Jackson 3.
        assertThrows<MismatchedInputException> {
            mapper.readValue("""{"id":null}""", FieldAnnotated::class.java)
        }
        val lenient = JsonMapper.builder()
            .addModule(IdKitJacksonModule())
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build()
        assertEquals(0L, lenient.readValue("""{"id":null}""", FieldAnnotated::class.java).id)
    }

    // --- containers ------------------------------------------------------------------------------

    @Test
    fun `collections, arrays, and map values of Long are written as strings`() {
        val value = Containers().apply {
            list = listOf(1L, null, Long.MAX_VALUE)
            set = linkedSetOf(2L, 3L)
            boxedArray = arrayOf(4L)
            primitiveArray = longArrayOf(5L, -6L)
            map = linkedMapOf("a" to 7L)
            plainList = listOf(8L)
        }
        assertJson("""{"list":["1",null,"9223372036854775807"],"set":["2","3"],"boxedArray":["4"],""" +
                    """"primitiveArray":["5","-6"],"map":{"a":"7"},"plainList":[8]}""", mapper.writeValueAsString(value),
        )
    }

    @Test
    fun `container elements are read from strings or numbers`() {
        val json = """{"list":["1",2,null],"set":[3,"4"],"boxedArray":["5"],"primitiveArray":["6",7],""" +
                """"map":{"a":"8","b":9},"plainList":[10]}"""
        val value = mapper.readValue(json, Containers::class.java)
        assertEquals(listOf(1L, 2L, null), value.list)
        assertEquals(setOf(3L, 4L), value.set)
        assertArrayEquals(arrayOf(5L), value.boxedArray)
        assertArrayEquals(longArrayOf(6L, 7L), value.primitiveArray)
        assertEquals(mapOf("a" to 8L, "b" to 9L), value.map)
        assertEquals(listOf(10L), value.plainList)
    }

    @Test
    fun `round trip of containers is lossless`() {
        val value = Containers().apply {
            list = listOf(Long.MIN_VALUE, (1L shl 60) + 1)
            primitiveArray = LongArray(20) { (1L shl 55) + it }
            map = mapOf("x" to Long.MAX_VALUE)
        }
        val back = mapper.readValue(mapper.writeValueAsString(value), Containers::class.java)
        assertEquals(value.list, back.list)
        assertArrayEquals(value.primitiveArray, back.primitiveArray)
        assertEquals(value.map, back.map)
    }

    @Test
    fun `invalid container elements are rejected`() {
        assertThrows<MismatchedInputException> {
            mapper.readValue("""{"list":["1.0"]}""", Containers::class.java)
        }
        assertThrows<MismatchedInputException> {
            mapper.readValue("""{"primitiveArray":["1",null]}""", Containers::class.java)
        }
        assertThrows<MismatchedInputException> {
            mapper.readValue("""{"primitiveArray":"1"}""", Containers::class.java)
        }
        assertThrows<MismatchedInputException> {
            mapper.readValue("""{"map":{"a":"x"}}""", Containers::class.java)
        }
    }

    @Test
    fun `an empty primitive array round-trips`() {
        val back = mapper.readValue("""{"primitiveArray":[]}""", Containers::class.java)
        assertArrayEquals(LongArray(0), back.primitiveArray)
    }

    @Test
    fun `NON_EMPTY inclusion omits an empty primitive array but keeps a filled one`() {
        assertJson("{}", mapper.writeValueAsString(NonEmptyArray()))
        assertJson("""{"ids":["1"]}""", mapper.writeValueAsString(NonEmptyArray().apply { ids = longArrayOf(1L) }))
    }

    // --- misuse ----------------------------------------------------------------------------------

    @Test
    fun `annotating an unsupported type fails loudly in both directions`() {
        for (type in listOf(OnString::class.java, OnStringList::class.java, OnNestedList::class.java, OnInt::class.java)) {
            val write = assertThrows<InvalidDefinitionException>("serializing ${type.simpleName}") {
                mapper.writeValueAsString(type.getDeclaredConstructor().newInstance())
            }
            assertTrue(write.message!!.contains("@JsonStringId supports"), write.message)
            assertThrows<InvalidDefinitionException>("deserializing ${type.simpleName}") {
                mapper.readValue("{}", type)
            }
        }
    }

    @Test
    fun `without the module the annotation has no effect`() {
        val plain = JsonMapper()
        assertJson("""{"id":7,"count":0}""", plain.writeValueAsString(FieldAnnotated().apply { id = 7 }))
    }
}
