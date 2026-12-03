package io.github.dornol.idkit.validation

import io.github.dornol.idkit.nanoid.NanoIdGenerator
import io.github.dornol.idkit.typeid.TypeIdGenerator
import io.github.dornol.idkit.typeid.TypeIdParser
import jakarta.validation.ConstraintViolation
import jakarta.validation.Validation
import jakarta.validation.ValidationException
import jakarta.validation.Validator
import jakarta.validation.constraints.NotNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TypeIdAndNanoIdValidationTest {

    private lateinit var validator: Validator

    @BeforeAll
    fun setUp() {
        validator = Validation.buildDefaultValidatorFactory().validator
    }

    private fun <T : Any> messages(bean: T): List<String> =
        validator.validate(bean).map(ConstraintViolation<T>::getMessage)

    // --- TypeID --------------------------------------------------------------------------------

    data class AnyTypeId(@field:ValidTypeId val value: String?)
    data class UserTypeId(@field:ValidTypeId(prefixes = ["user"]) val value: String?)
    data class UserOrBareTypeId(@field:ValidTypeId(prefixes = ["user", ""]) val value: CharSequence?)
    data class RequiredTypeId(@field:ValidTypeId @field:NotNull val value: String?)
    data class CustomMessageTypeId(@field:ValidTypeId(message = "bad id") val value: String?)
    data class InvalidPrefixConfig(@field:ValidTypeId(prefixes = ["User"]) val value: String?)

    @Test
    fun `ValidTypeId accepts generated TypeIDs with any prefix`() {
        assertTrue(messages(AnyTypeId(TypeIdGenerator("user").nextId())).isEmpty())
        assertTrue(messages(AnyTypeId(TypeIdGenerator("order_line").nextId())).isEmpty())
        assertTrue(messages(AnyTypeId(TypeIdGenerator("").nextId())).isEmpty())
    }

    @Test
    fun `ValidTypeId accepts the spec's valid vectors`() {
        assertTrue(messages(AnyTypeId("prefix_00000000000000000000000000")).isEmpty())
        assertTrue(messages(AnyTypeId("prefix_7zzzzzzzzzzzzzzzzzzzzzzzzz")).isEmpty())
        assertTrue(messages(AnyTypeId("pre_fix_00000000000000000000000000")).isEmpty())
    }

    @Test
    fun `ValidTypeId rejects malformed TypeIDs`() {
        val suffix = TypeIdParser.encode("", UUID.randomUUID())
        for (bad in listOf(
            "",
            "user_",
            "_$suffix",
            "User_$suffix",
            "user_${suffix.uppercase()}",
            "user_8zzzzzzzzzzzzzzzzzzzzzzzzz",
            "user-$suffix",
            "user_${suffix.dropLast(1)}",
        )) {
            assertEquals(listOf("must be a valid TypeID"), messages(AnyTypeId(bad)), bad)
        }
    }

    @Test
    fun `ValidTypeId accepts null`() {
        assertTrue(messages(AnyTypeId(null)).isEmpty())
        assertEquals(1, messages(RequiredTypeId(null)).size)
    }

    @Test
    fun `ValidTypeId with prefixes accepts only the listed prefixes`() {
        assertTrue(messages(UserTypeId(TypeIdGenerator("user").nextId())).isEmpty())
        assertEquals(1, messages(UserTypeId(TypeIdGenerator("users").nextId())).size)
        assertEquals(1, messages(UserTypeId(TypeIdGenerator("order").nextId())).size)
        assertEquals(1, messages(UserTypeId(TypeIdGenerator("").nextId())).size)
    }

    @Test
    fun `an empty entry in prefixes allows a bare TypeID`() {
        assertTrue(messages(UserOrBareTypeId(TypeIdGenerator("user").nextId())).isEmpty())
        assertTrue(messages(UserOrBareTypeId(StringBuilder(TypeIdGenerator("").nextId()))).isEmpty())
        assertEquals(1, messages(UserOrBareTypeId(TypeIdGenerator("order").nextId())).size)
    }

    @Test
    fun `prefix matching uses the last underscore`() {
        val holder = UserTypeId(TypeIdGenerator("super_user").nextId())
        assertEquals(1, messages(holder).size)
    }

    @Test
    fun `ValidTypeId uses a custom message`() {
        assertEquals(listOf("bad id"), messages(CustomMessageTypeId("nope")))
    }

    @Test
    fun `an invalid prefix in the annotation fails validation`() {
        val failure = assertThrows<ValidationException> { validator.validate(InvalidPrefixConfig("x")) }
        val causes = generateSequence<Throwable>(failure) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(causes.any { "'User'" in it }, causes.toString())
    }

    class TypeIdService {
        @Suppress("UNUSED_PARAMETER")
        fun find(@ValidTypeId(prefixes = ["user"]) id: String) = Unit
    }

    @Test
    fun `ValidTypeId validates method parameters`() {
        val method = TypeIdService::class.java.getMethod("find", String::class.java)
        val executable = validator.forExecutables()
        val ok = executable.validateParameters(TypeIdService(), method, arrayOf(TypeIdGenerator("user").nextId()))
        val bad = executable.validateParameters(TypeIdService(), method, arrayOf(TypeIdGenerator("order").nextId()))
        assertTrue(ok.isEmpty())
        assertEquals(1, bad.size)
    }

    // --- NanoID --------------------------------------------------------------------------------

    data class DefaultNanoId(@field:ValidNanoId val value: String?)
    data class ShortNanoId(@field:ValidNanoId(size = 12) val value: CharSequence?)
    data class HexNanoId(@field:ValidNanoId(size = 16, alphabet = "0123456789abcdef") val value: String?)
    data class RequiredNanoId(@field:ValidNanoId @field:NotNull val value: String?)
    data class ZeroSizeConfig(@field:ValidNanoId(size = 0) val value: String?)
    data class OneCharAlphabetConfig(@field:ValidNanoId(alphabet = "a") val value: String?)

    @Test
    fun `ValidNanoId accepts ids from the default generator`() {
        val generator = NanoIdGenerator()
        repeat(200) { assertTrue(messages(DefaultNanoId(generator.nextId())).isEmpty()) }
    }

    @Test
    fun `ValidNanoId mirrors a customized generator`() {
        val generator = NanoIdGenerator(size = 16, alphabet = "0123456789abcdef")
        repeat(200) { assertTrue(messages(HexNanoId(generator.nextId())).isEmpty()) }
        assertTrue(messages(ShortNanoId(StringBuilder(NanoIdGenerator(size = 12).nextId()))).isEmpty())
    }

    @Test
    fun `ValidNanoId rejects a wrong length`() {
        val id = NanoIdGenerator().nextId()
        assertEquals(listOf("must be a valid NanoID"), messages(DefaultNanoId(id.drop(1))))
        assertEquals(1, messages(DefaultNanoId(id + "A")).size)
        assertEquals(1, messages(DefaultNanoId("")).size)
        assertEquals(1, messages(ShortNanoId(id)).size)
    }

    @Test
    fun `ValidNanoId rejects characters outside the alphabet`() {
        assertEquals(1, messages(DefaultNanoId("A".repeat(20) + "!")).size)
        assertEquals(1, messages(DefaultNanoId("A".repeat(20) + " ")).size)
        assertEquals(1, messages(HexNanoId("0123456789abcdeF")).size)
        assertTrue(messages(HexNanoId("0123456789abcdef")).isEmpty())
    }

    @Test
    fun `ValidNanoId accepts null`() {
        assertTrue(messages(DefaultNanoId(null)).isEmpty())
        assertEquals(1, messages(RequiredNanoId(null)).size)
    }

    @Test
    fun `an invalid size or alphabet in the annotation fails validation`() {
        assertThrows<ValidationException> { validator.validate(ZeroSizeConfig("x")) }
        assertThrows<ValidationException> { validator.validate(OneCharAlphabetConfig("x")) }
    }
}
