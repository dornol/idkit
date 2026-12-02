package io.github.dornol.idkit.jdbc

import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ThreadLocalRandom

/**
 * Runs [block] with auto-commit disabled and restores the connection's previous auto-commit
 * mode afterwards, so a pooled connection is never handed back in manual-commit mode (not every
 * pool resets it on return).
 *
 * [block] is responsible for calling `commit()` or `rollback()` on every normal or early-return
 * path. If [block] throws, the transaction is rolled back here. Auto-commit is **not** restored
 * when that rollback itself fails: switching auto-commit on mid-transaction commits the pending
 * work per the JDBC contract, which would persist a half-applied change.
 */
internal inline fun <R> Connection.inManualTransaction(block: () -> R): R {
    val previousAutoCommit = autoCommit
    if (previousAutoCommit) autoCommit = false
    var rollbackFailed = false
    try {
        return block()
    } catch (failure: Throwable) {
        try {
            rollback()
        } catch (rollbackFailure: Exception) {
            rollbackFailed = true
            failure.addSuppressed(rollbackFailure)
        }
        throw failure
    } finally {
        if (previousAutoCommit && !rollbackFailed) {
            try {
                autoCommit = true
            } catch (_: Exception) {
                // The connection is likely broken; the pool will discard it.
            }
        }
    }
}

/** Total attempts (first try included) for an operation that lost a concurrency race. */
internal const val MAX_CONFLICT_ATTEMPTS: Int = 8

/**
 * Vendor codes that mean "duplicate key" when reported with SQLState class 23. Class 23 alone also
 * covers NOT NULL, CHECK, and foreign-key violations, which fail identically on every retry.
 */
private val UNIQUE_VIOLATION_VENDOR_CODES = setOf(
    1,    // Oracle ORA-00001 unique constraint violated
    1062, // MySQL/MariaDB ER_DUP_ENTRY
    2601, // SQL Server duplicate key in unique index
    2627, // SQL Server PRIMARY KEY / UNIQUE constraint violation
)

/**
 * `true` when [failure] means "another transaction won a race for the same row", so re-running
 * the whole transaction can succeed:
 *  - a unique violation from a concurrent first insert: the standard SQLState `23505`, or class
 *    23 with a vendor duplicate-key code (MySQL/MariaDB, SQL Server, and Oracle report `23000`);
 *  - a deadlock, serialization failure, or transaction rollback (SQLState class 40);
 *  - an Oracle deadlock, which is reported as `61000` / ORA-00060.
 *
 * Deterministic failures — NOT NULL, CHECK, or foreign-key violations, or a driver's generic
 * error code that merely equals one of the vendor codes above — are not retried.
 */
internal fun isRetryableConflict(failure: SQLException): Boolean {
    val state = failure.sqlState.orEmpty()
    return when {
        state.startsWith("40") -> true
        state == "23505" -> true
        state.startsWith("23") -> failure.errorCode in UNIQUE_VIOLATION_VENDOR_CODES
        state == "61000" -> failure.errorCode == 60
        else -> false
    }
}

/** Short, jittered pause before retry [attempt] so racing callers do not retry in lockstep. */
internal fun pauseBeforeConflictRetry(attempt: Int) {
    val millis = 5L * attempt + ThreadLocalRandom.current().nextLong(5L)
    try {
        Thread.sleep(millis)
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException("Interrupted while retrying a conflicting JDBC operation", interrupted)
    }
}

/**
 * Runs [block], re-running it after retryable concurrency conflicts up to
 * [MAX_CONFLICT_ATTEMPTS] times in total. Only for blocks without external side effects.
 */
internal inline fun <R> retryOnConflict(block: () -> R): R {
    var attempt = 1
    while (true) {
        try {
            return block()
        } catch (failure: SQLException) {
            if (!isRetryableConflict(failure) || attempt >= MAX_CONFLICT_ATTEMPTS) throw failure
            pauseBeforeConflictRetry(attempt++)
        }
    }
}
