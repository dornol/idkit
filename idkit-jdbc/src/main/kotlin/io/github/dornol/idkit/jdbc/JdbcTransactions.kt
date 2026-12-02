package io.github.dornol.idkit.jdbc

import java.sql.Connection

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
