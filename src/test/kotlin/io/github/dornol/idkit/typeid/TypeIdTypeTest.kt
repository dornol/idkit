package io.github.dornol.idkit.typeid

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testing.testUuidV7IdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class TypeIdTypeTest {

    @JvmInline
    value class UserId(val value: String)

    @JvmInline
    value class OrderId(val value: String)

    object UserIds : TypeIdType<UserId>("user", ::UserId)

    object OrderIds : TypeIdType<OrderId>("order", ::OrderId)

    @Test
    fun `nextId wraps a TypeID with the type's prefix`() {
        val id: UserId = UserIds.nextId()
        assertTrue(id.value.startsWith("user_"), id.value)
        assertTrue(TypeIdParser.isValid(id.value))
        assertEquals(7, TypeIdParser.uuidOf(id.value).version())
    }

    @Test
    fun `ids of one type sort in generation order`() {
        val ids = List(1_000) { UserIds.nextId().value }
        assertEquals(ids.sorted(), ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `parse accepts only the type's own prefix`() {
        val user = UserIds.nextId()
        assertEquals(user, UserIds.parse(user.value))
        val wrongPrefix = assertThrows<IllegalArgumentException> { UserIds.parse(OrderIds.nextId().value) }
        assertTrue(wrongPrefix.message!!.contains("'user'"), wrongPrefix.message)
        assertThrows<IllegalArgumentException> { UserIds.parse("user_not-a-typeid") }
        assertThrows<IllegalArgumentException> { UserIds.parse(user.value.uppercase()) }
        assertThrows<IllegalArgumentException> { UserIds.parse("super_" + user.value) }
    }

    @Test
    fun `isValid checks format and prefix without throwing`() {
        assertTrue(UserIds.isValid(UserIds.nextId().value))
        assertFalse(UserIds.isValid(OrderIds.nextId().value))
        assertFalse(UserIds.isValid(""))
        assertFalse(UserIds.isValid("user_"))
        assertFalse(UserIds.isValid("garbage"))
    }

    @Test
    fun `fromUuid round-trips through TypeIdParser`() {
        val uuid = UUID.fromString("01890a5d-ac96-774b-bcce-b302099a8057")
        val id = UserIds.fromUuid(uuid)
        assertEquals("user_01h455vb4pex5vsknk084sn02q", id.value)
        assertEquals(uuid, TypeIdParser.uuidOf(id.value))
    }

    @Test
    fun `an empty prefix makes bare TypeIDs`() {
        val bare = TypeIdType("", ::UserId)
        val id = bare.nextId()
        assertEquals(26, id.value.length)
        assertEquals(id, bare.parse(id.value))
        assertFalse(bare.isValid(UserIds.nextId().value))
    }

    @Test
    fun `an invalid prefix is rejected at construction`() {
        assertThrows<IllegalArgumentException> { TypeIdType("User", ::UserId) }
        assertThrows<IllegalArgumentException> { TypeIdType("user_", ::UserId) }
    }

    @Test
    fun `a custom UUID generator and its batch are used`() {
        val clock = TestClock(1_700_000_000_000L)
        val uuids = testUuidV7IdGenerator(clock)
        val batchCalls = AtomicInteger()
        val counting = object : IdGenerator<UUID> {
            override fun nextId(): UUID = uuids.nextId()
            override fun nextIds(count: Int): List<UUID> = uuids.nextIds(count).also { batchCalls.incrementAndGet() }
        }
        val users = TypeIdType("user", ::UserId, counting)
        val ids = users.nextIds(5)
        assertEquals(5, ids.size)
        assertEquals(1, batchCalls.get())
        ids.forEach { assertEquals(1_700_000_000_000L, TypeIdParser.timestampOf(it.value).toEpochMilli()) }
    }

    @Test
    fun `works with a plain class factory as Java callers would use`() {
        data class AccountId(val value: String)
        val accounts = TypeIdType("account", { AccountId(it) })
        assertTrue(accounts.nextId().value.startsWith("account_"))
    }
}
