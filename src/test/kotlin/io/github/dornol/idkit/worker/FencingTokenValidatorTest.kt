package io.github.dornol.idkit.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FencingTokenValidatorTest {
    @Test
    fun `accepts only strictly newer tokens per resource`() {
        val validator = InMemoryFencingTokenValidator()

        assertTrue(validator.accept("orders", 3))
        assertFalse(validator.accept("orders", 3))
        assertFalse(validator.accept("orders", 2))
        assertTrue(validator.accept("orders", 4))
        assertTrue(validator.accept("payments", 1))
        assertEquals(4L, validator.current("orders"))
    }

    @Test
    fun `requireNewer exposes stale token details`() {
        val validator = InMemoryFencingTokenValidator()
        validator.requireNewer("orders", 7)

        val error = assertThrows<StaleFencingTokenException> {
            validator.requireNewer("orders", 6)
        }
        assertEquals("orders", error.resource)
        assertEquals(6L, error.fencingToken)
        assertEquals(7L, error.currentToken)
    }

    @Test
    fun `concurrent tokens leave the maximum token accepted`() {
        val validator = InMemoryFencingTokenValidator()
        val executor = Executors.newFixedThreadPool(8)
        try {
            val futures = (1L..100L).map { token ->
                executor.submit<Boolean> { validator.accept("orders", token) }
            }
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(100L, validator.current("orders"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `current is null for a resource that never accepted a token`() {
        assertNull(InMemoryFencingTokenValidator().current("orders"))
    }

    @Test
    fun `clear forgets one resource so its tokens start over, leaving others alone`() {
        val validator = InMemoryFencingTokenValidator()
        validator.accept("orders", 9)
        validator.accept("payments", 4)

        validator.clear("orders")

        assertNull(validator.current("orders"))
        assertTrue(validator.accept("orders", 1), "a cleared resource accepts any positive token again")
        assertEquals(4L, validator.current("payments"))
        validator.clear("never-seen") // clearing an unknown resource is a no-op
        assertNull(validator.current("never-seen"))
    }

    @Test
    fun `requireNewer on a fresh resource accepts and records the token`() {
        val validator = InMemoryFencingTokenValidator()
        validator.requireNewer("orders", 1)
        assertEquals(1L, validator.current("orders"))
        val equal = assertThrows<StaleFencingTokenException> { validator.requireNewer("orders", 1) }
        assertEquals("Stale fencing token for resource 'orders': received=1, current=1", equal.message)
    }

    @Test
    fun `blank resources and non-positive tokens are rejected before any state changes`() {
        val validator = InMemoryFencingTokenValidator()
        for (resource in listOf("", " ", "\t")) {
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { validator.current(resource) }.message)
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { validator.accept(resource, 1) }.message)
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { validator.requireNewer(resource, 1) }.message)
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { validator.clear(resource) }.message)
        }
        for (token in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertEquals("fencingToken must be > 0", assertThrows<IllegalArgumentException> { validator.accept("orders", token) }.message)
            assertEquals("fencingToken must be > 0", assertThrows<IllegalArgumentException> { validator.requireNewer("orders", token) }.message)
        }
        assertNull(validator.current("orders"))
    }

    @Test
    fun `the default requireNewer validates arguments before calling the implementation`() {
        var calls = 0
        val validator = object : FencingTokenValidator {
            override fun current(resource: String): Long? { calls++; return null }
            override fun accept(resource: String, fencingToken: Long): Boolean { calls++; return true }
        }
        assertThrows<IllegalArgumentException> { validator.requireNewer(" ", 1) }
        assertThrows<IllegalArgumentException> { validator.requireNewer("orders", 0) }
        assertEquals(0, calls)
        validator.requireNewer("orders", 1)
        assertEquals(1, calls, "an accepted token does not read current()")
    }
}
