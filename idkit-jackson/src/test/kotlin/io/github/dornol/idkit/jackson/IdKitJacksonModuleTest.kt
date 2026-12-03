package io.github.dornol.idkit.jackson

import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class IdKitJacksonModuleTest {

    private val allLongs: ObjectMapper =
        JsonMapper.builder().addModule(IdKitJacksonModule(allLongsAsStrings = true)).build()

    class Mixed {
        var boxed: Long? = 1
        var primitive: Long = 2
        var array: LongArray = longArrayOf(3)
        var list: List<Long> = listOf(4)
        var map: Map<String, Long> = mapOf("k" to 5)
        var int: Int = 6
        var double: Double = 7.5
    }

    @Test
    fun `allLongsAsStrings writes every long as a string and leaves other numbers alone`() {
        assertJson("""{"boxed":"1","primitive":"2","array":["3"],"list":["4"],"map":{"k":"5"},"int":6,"double":7.5}""", allLongs.writeValueAsString(Mixed()),
        )
    }

    @Test
    fun `allLongsAsStrings applies to top-level values`() {
        assertEquals("\"9007199254740993\"", allLongs.writeValueAsString(9007199254740993L))
        assertEquals("[\"1\",\"2\"]", allLongs.writeValueAsString(longArrayOf(1, 2)))
        assertEquals(9007199254740993L, allLongs.readValue("\"9007199254740993\"", Long::class.java))
        assertEquals(
            listOf(1L, 2L),
            allLongs.readValue("[\"1\",2]", object : TypeReference<List<Long>>() {}),
        )
    }

    @Test
    fun `allLongsAsStrings round-trips and reads with the strict rules`() {
        val json = allLongs.writeValueAsString(Mixed())
        val back = allLongs.readValue(json, Mixed::class.java)
        assertEquals(1L, back.boxed)
        assertEquals(2L, back.primitive)
        assertArrayEquals(longArrayOf(3), back.array)
        assertEquals(listOf(4L), back.list)
        assertEquals(mapOf("k" to 5L), back.map)

        assertThrows<MismatchedInputException> { allLongs.readValue("""{"boxed":"1.0"}""", Mixed::class.java) }
        assertThrows<MismatchedInputException> { allLongs.readValue("""{"primitive":"007"}""", Mixed::class.java) }
    }

    @Test
    fun `the default module leaves unannotated longs as numbers`() {
        val mapper = JsonMapper.builder().addModule(IdKitJacksonModule()).build()
        assertJson("""{"boxed":1,"primitive":2,"array":[3],"list":[4],"map":{"k":5},"int":6,"double":7.5}""", mapper.writeValueAsString(Mixed()),
        )
    }

    @Test
    fun `findAndAddModules does not pick the module up implicitly`() {
        // Spring Boot 4 calls findAndAddModules by default; service-loader registration would
        // defeat idkit.jackson.enabled=false.
        val mapper = JsonMapper.builder().findAndAddModules().build()
        assertTrue(mapper.registeredModules().none { it is IdKitJacksonModule })
        val value = JsonStringIdTest.FieldAnnotated().apply { id = 9 }
        assertJson("""{"id":9,"count":0}""", mapper.writeValueAsString(value))
    }

    @Test
    fun `modules with different settings are both kept, identical ones collapse`() {
        assertEquals(IdKitJacksonModule().registrationId, IdKitJacksonModule(false).registrationId)
        assertNotEquals(IdKitJacksonModule().registrationId, IdKitJacksonModule(true).registrationId)

        val both = JsonMapper.builder()
            .addModule(IdKitJacksonModule())
            .addModule(IdKitJacksonModule(allLongsAsStrings = true))
            .build()
        assertEquals(2, both.registeredModules().count { it is IdKitJacksonModule })
        assertJson(
            """{"boxed":"1","primitive":"2","array":["3"],"list":["4"],"map":{"k":"5"},"int":6,"double":7.5}""",
            both.writeValueAsString(Mixed()),
        )

        val twice = JsonMapper.builder().addModule(IdKitJacksonModule()).addModule(IdKitJacksonModule()).build()
        assertEquals(1, twice.registeredModules().count { it is IdKitJacksonModule })
    }

    @Test
    fun `module exposes its setting`() {
        assertEquals(false, IdKitJacksonModule().allLongsAsStrings)
        assertEquals(true, IdKitJacksonModule(true).allLongsAsStrings)
        assertEquals("IdKitJacksonModule", IdKitJacksonModule().moduleName)
    }
}
