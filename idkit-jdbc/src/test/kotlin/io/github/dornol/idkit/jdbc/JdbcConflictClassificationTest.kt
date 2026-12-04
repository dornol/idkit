package io.github.dornol.idkit.jdbc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger

class JdbcConflictClassificationTest {

    private fun conflict(state: String?, vendorCode: Int) = SQLException("simulated", state, vendorCode)

    @Test
    fun `races between concurrent transactions are retryable`() {
        val retryable = listOf(
            "23505" to 0,    // PostgreSQL / standard unique violation
            "23000" to 1,    // Oracle ORA-00001
            "23000" to 1062, // MySQL / MariaDB duplicate entry
            "23000" to 2601, // SQL Server duplicate key in unique index
            "23000" to 2627, // SQL Server PRIMARY KEY violation
            "40001" to 0,    // serialization failure
            "40001" to 1213, // MySQL / MariaDB deadlock
            "40001" to 1205, // SQL Server deadlock victim
            "40P01" to 0,    // PostgreSQL deadlock
            "40000" to 0,    // transaction rollback
            "61000" to 60,   // Oracle ORA-00060 deadlock
        )
        for ((state, code) in retryable) {
            assertTrue(isRetryableConflict(conflict(state, code)), "$state/$code must be retried")
        }
    }

    @Test
    fun `deterministic failures are not retried`() {
        val deterministic = listOf(
            "23502" to 0,     // NOT NULL violation
            "23514" to 0,     // CHECK violation
            "23503" to 0,     // foreign-key violation
            "23000" to 1048,  // MySQL column cannot be null
            "23000" to 547,   // SQL Server constraint (FK/CHECK) conflict
            "23000" to 0,     // class 23 without a known duplicate-key code
            "HY000" to 1,     // a driver's generic error code 1 (e.g. SQLite) is not ORA-00001
            "61000" to 0,     // Oracle class 61 other than ORA-00060
            "42501" to 0,     // insufficient privilege
            "08006" to 0,     // connection failure
            "42P01" to 0,     // undefined table
        )
        for ((state, code) in deterministic) {
            assertFalse(isRetryableConflict(conflict(state, code)), "$state/$code must not be retried")
        }
        assertFalse(isRetryableConflict(conflict(null, 1)), "missing SQLState with code 1")
        assertFalse(isRetryableConflict(conflict(null, 60)), "missing SQLState with code 60")
    }

    @Test
    fun `retryOnConflict re-runs only retryable failures up to the attempt limit`() {
        val conflictAttempts = AtomicInteger()
        val ex = assertThrows<SQLException> {
            retryOnConflict<Unit> {
                conflictAttempts.incrementAndGet()
                throw conflict("40001", 0)
            }
        }
        assertEquals("40001", ex.sqlState)
        assertEquals(MAX_CONFLICT_ATTEMPTS, conflictAttempts.get())

        val checkAttempts = AtomicInteger()
        assertThrows<SQLException> {
            retryOnConflict<Unit> {
                checkAttempts.incrementAndGet()
                throw conflict("23514", 0)
            }
        }
        assertEquals(1, checkAttempts.get(), "a CHECK violation fails on the first attempt")

        val recovering = AtomicInteger()
        val result = retryOnConflict {
            if (recovering.incrementAndGet() < 3) throw conflict("23505", 0)
            "done"
        }
        assertEquals("done", result)
        assertEquals(3, recovering.get())
    }

    @Test
    fun `an interrupt during the conflict retry pause stops retrying and keeps the interrupt flag`() {
        val attempts = AtomicInteger()
        Thread.currentThread().interrupt()
        try {
            val ex = assertThrows<IllegalStateException> {
                retryOnConflict<Unit> {
                    attempts.incrementAndGet()
                    throw conflict("40001", 0)
                }
            }
            assertEquals("Interrupted while retrying a conflicting JDBC operation", ex.message)
            assertTrue(ex.cause is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1, attempts.get(), "no attempt after the interrupted pause")
        } finally {
            Thread.interrupted()
        }
    }

    /** Records calls on a fake connection; [failRollback] makes `rollback()` throw. */
    private class FakeConnection(var autoCommit: Boolean, private val failRollback: Boolean = false) {
        val calls = mutableListOf<String>()
        val connection = Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "getAutoCommit" -> autoCommit
                "setAutoCommit" -> { autoCommit = args[0] as Boolean; calls += "autoCommit=$autoCommit"; null }
                "rollback" -> { calls += "rollback"; if (failRollback) throw SQLException("rollback failed"); null }
                "commit" -> { calls += "commit"; null }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Connection
    }

    @Test
    fun `inManualTransaction disables auto-commit for the block and restores it afterwards`() {
        val fake = FakeConnection(autoCommit = true)
        val result = fake.connection.inManualTransaction {
            assertFalse(fake.autoCommit, "the block runs in manual-commit mode")
            fake.connection.commit()
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("autoCommit=false", "commit", "autoCommit=true"), fake.calls)
    }

    @Test
    fun `inManualTransaction leaves a connection already in manual-commit mode alone`() {
        val fake = FakeConnection(autoCommit = false)
        fake.connection.inManualTransaction { fake.connection.commit() }
        assertEquals(listOf("commit"), fake.calls)
        assertFalse(fake.autoCommit)
    }

    @Test
    fun `a failing block is rolled back and auto-commit is restored`() {
        val fake = FakeConnection(autoCommit = true)
        val failure = assertThrows<IllegalStateException> {
            fake.connection.inManualTransaction<Unit> { error("block failed") }
        }
        assertEquals("block failed", failure.message)
        assertEquals(0, failure.suppressed.size)
        assertEquals(listOf("autoCommit=false", "rollback", "autoCommit=true"), fake.calls)
    }

    @Test
    fun `a failing rollback is attached to the block failure and auto-commit stays off`() {
        // Turning auto-commit back on mid-transaction would commit the half-applied work.
        val fake = FakeConnection(autoCommit = true, failRollback = true)
        val failure = assertThrows<IllegalStateException> {
            fake.connection.inManualTransaction<Unit> { error("block failed") }
        }
        assertEquals(listOf("rollback failed"), failure.suppressed.map { it.message })
        assertEquals(listOf("autoCommit=false", "rollback"), fake.calls)
        assertFalse(fake.autoCommit)
    }
}
