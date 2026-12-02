package io.github.dornol.idkit.jdbc

import io.github.dornol.idkit.worker.FencedOperationExecutor
import io.github.dornol.idkit.worker.FencedOperationResult
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** Binds fencing-token advancement and a JDBC side effect to one transaction. */
class JdbcFencedOperationExecutor(
    private val dataSource: DataSource,
    private val dialect: JdbcLeaseDialect = JdbcLeaseDialect.POSTGRESQL,
    private val tableName: String = "idkit_fencing_token",
) : FencedOperationExecutor {
    init { requireSimpleSqlIdentifier(tableName) }

    fun initialize() = JdbcFencingTokenValidator(dataSource, dialect, tableName).initialize()

    /**
     * Advances the fencing token for [resource] and runs [operation] in the same transaction.
     * The callback must use the supplied connection for the side effect.
     *
     * When the token advance loses a concurrency race — two callers creating the same resource
     * row at once (a unique violation from `MERGE` on SQL Server/Oracle) or a deadlock (MySQL/
     * MariaDB) — the transaction is rolled back and the attempt is retried, so callers see
     * [FencedOperationResult.APPLIED] or [FencedOperationResult.REJECTED_STALE] rather than a raw
     * constraint error. Only the token-advance phase is retried: once [operation] has started,
     * any failure (including one from `commit`) propagates unchanged, so a side effect is never
     * run twice by this method.
     */
    fun executeWithConnection(resource: String, fencingToken: Long, operation: (Connection) -> Unit): FencedOperationResult {
        require(resource.isNotBlank()) { "resource must not be blank" }
        require(fencingToken > 0) { "fencingToken must be > 0" }
        var attempt = 1
        while (true) {
            try {
                return attemptOnce(resource, fencingToken, operation)
            } catch (conflict: TokenAdvanceConflict) {
                if (attempt >= MAX_CONFLICT_ATTEMPTS) throw conflict.sqlFailure
                pauseBeforeConflictRetry(attempt++)
            }
        }
    }

    private fun attemptOnce(resource: String, fencingToken: Long, operation: (Connection) -> Unit): FencedOperationResult {
        dataSource.connection.use { connection ->
            connection.inManualTransaction {
                val applied = try {
                    advanceToken(connection, resource, fencingToken)
                } catch (failure: SQLException) {
                    // Raised before the side effect: safe to roll back and run the attempt again.
                    if (isRetryableConflict(failure)) throw TokenAdvanceConflict(failure)
                    throw failure
                }
                // `null` = the current token is already newer or equal. A zero-row compare-and-set
                // means another owner already advanced the token, including the race where this
                // transaction observed no row before it was inserted by a concurrent transaction.
                // Never execute the side effect then.
                if (applied != true) {
                    connection.rollback()
                    return FencedOperationResult.REJECTED_STALE
                }
                operation(connection)
                connection.commit()
                return FencedOperationResult.APPLIED
            }
        }
    }

    /** Returns `true` when the token was advanced, `false`/`null` when it is stale. */
    private fun advanceToken(connection: Connection, resource: String, fencingToken: Long): Boolean? {
        if (dialect === JdbcLeaseDialect.MYSQL || dialect === JdbcLeaseDialect.MARIADB) {
            return advanceMySql(connection, resource, fencingToken)
        }
        val current = connection.prepareStatement("SELECT fencing_token FROM $tableName WHERE resource_key = ?").use { statement ->
            statement.setString(1, resource)
            statement.executeQuery().use { result -> if (result.next()) result.getLong(1) else null }
        }
        if (current != null && fencingToken <= current) return null
        return connection.prepareStatement(dialect.fencedOperationSql(tableName)).use { statement ->
            statement.setString(1, resource)
            statement.setLong(2, fencingToken)
            statement.executeUpdate() > 0
        }
    }

    private fun advanceMySql(connection: Connection, resource: String, fencingToken: Long): Boolean {
        val inserted = connection.prepareStatement(
            "INSERT IGNORE INTO $tableName (resource_key, fencing_token) VALUES (?, ?)",
        ).use { statement ->
            statement.setString(1, resource)
            statement.setLong(2, fencingToken)
            statement.executeUpdate()
        }
        if (inserted > 0) return true

        val current = connection.prepareStatement(
            "SELECT fencing_token FROM $tableName WHERE resource_key = ? FOR UPDATE",
        ).use { statement ->
            statement.setString(1, resource)
            statement.executeQuery().use { result -> if (result.next()) result.getLong(1) else null }
        }
        if (current == null || fencingToken <= current) return false
        return connection.prepareStatement(
            "UPDATE $tableName SET fencing_token = ? WHERE resource_key = ? AND fencing_token < ?",
        ).use { statement ->
            statement.setLong(1, fencingToken)
            statement.setString(2, resource)
            statement.setLong(3, fencingToken)
            statement.executeUpdate() == 1
        }
    }

    override fun execute(resource: String, fencingToken: Long, operation: () -> Unit): FencedOperationResult =
        executeWithConnection(resource, fencingToken) { operation() }

    /** Marks a retryable conflict raised while advancing the token (before the side effect). */
    private class TokenAdvanceConflict(val sqlFailure: SQLException) : RuntimeException(sqlFailure)
}
