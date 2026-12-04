package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import io.r2dbc.spi.R2dbcRollbackException
import io.r2dbc.spi.R2dbcTransientResourceException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import reactor.core.publisher.Mono
import java.util.concurrent.atomic.AtomicInteger

class R2dbcConflictClassificationTest {

    @Test
    fun `races are retryable`() {
        assertTrue(isRetryableConflict(R2dbcDataIntegrityViolationException("dup", "23505", 0)))
        assertTrue(isRetryableConflict(R2dbcDataIntegrityViolationException("dup", "23000", 1062)))
        assertTrue(isRetryableConflict(R2dbcDataIntegrityViolationException("dup", "23000", 2627)))
        assertTrue(isRetryableConflict(R2dbcDataIntegrityViolationException("dup", "23000", 1)))
        assertTrue(isRetryableConflict(R2dbcRollbackException("deadlock", "40001", 0)))
        assertTrue(isRetryableConflict(R2dbcRollbackException("deadlock", "40P01", 0)))
        assertTrue(isRetryableConflict(R2dbcTransientResourceException("deadlock", "61000", 60)))
        assertTrue(isRetryableConflict(R2dbcTransientResourceException("deadlock", null, 1205)))
    }

    @Test
    fun `deterministic failures are not retryable`() {
        assertFalse(isRetryableConflict(R2dbcDataIntegrityViolationException("not null", "23502", 0)))
        assertFalse(isRetryableConflict(R2dbcDataIntegrityViolationException("fk", "23000", 1452)))
        assertFalse(isRetryableConflict(R2dbcTransientResourceException("other", "61000", 1)))
        assertFalse(isRetryableConflict(R2dbcTransientResourceException("timeout", "HYT00", 1205)))
        assertFalse(isRetryableConflict(IllegalStateException("not an R2DBC failure")))
    }

    @Test
    fun `conflict retry gives up after the maximum attempts with the original failure`() {
        val attempts = AtomicInteger()
        val conflict = R2dbcRollbackException("deadlock", "40001", 0)
        val failure = assertThrows<R2dbcRollbackException> {
            Mono.defer { attempts.incrementAndGet(); Mono.error<Unit>(conflict) }
                .retryWhen(conflictRetry(::isRetryableConflict))
                .block()
        }
        assertEquals(conflict, failure)
        assertEquals(MAX_CONFLICT_ATTEMPTS, attempts.get())
    }

    @Test
    fun `conflict retry stops at a non-retryable failure`() {
        val attempts = AtomicInteger()
        assertThrows<IllegalStateException> {
            Mono.defer { attempts.incrementAndGet(); Mono.error<Unit>(IllegalStateException("boom")) }
                .retryWhen(conflictRetry(::isRetryableConflict))
                .block()
        }
        assertEquals(1, attempts.get())
    }
}
