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

/** Vendor codes for unique/deadlock races whose SQLState is not reliably 23xxx/40xxx. */
private val RETRYABLE_VENDOR_CODES = setOf(
    1,    // Oracle ORA-00001 unique constraint violated
    60,   // Oracle ORA-00060 deadlock detected
    1205, // SQL Server deadlock victim
    1213, // MySQL/MariaDB deadlock found
)

/**
 * `true` when [failure] means "another transaction won a race for the same row" — a unique
 * violation from a concurrent first insert (SQLState class 23) or a deadlock / serialization
 * failure (class 40). Re-running the whole transaction resolves these.
 */
internal fun isRetryableConflict(failure: SQLException): Boolean {
    val state = failure.sqlState.orEmpty()
    return state.startsWith("23") || state.startsWith("40") || failure.errorCode in RETRYABLE_VENDOR_CODES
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
