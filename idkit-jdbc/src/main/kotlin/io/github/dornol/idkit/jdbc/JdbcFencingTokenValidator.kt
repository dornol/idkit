package io.github.dornol.idkit.jdbc

import io.github.dornol.idkit.worker.FencingTokenValidator
import java.sql.Connection
import javax.sql.DataSource

/** Durable fencing validator backed by an atomic, dialect-specific upsert. */
class JdbcFencingTokenValidator(
    private val dataSource: DataSource,
    private val dialect: JdbcLeaseDialect = JdbcLeaseDialect.POSTGRESQL,
    private val tableName: String = "idkit_fencing_token",
) : FencingTokenValidator {
    init { requireIdentifier(tableName) }

    fun initialize() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute(dialect.createValidatorTableSql(tableName)) }
        }
    }

    override fun current(resource: String): Long? {
        requireResource(resource)
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT fencing_token FROM $tableName WHERE resource_key = ?").use { statement ->
                statement.setString(1, resource)
                statement.executeQuery().use { result ->
                    if (!result.next()) return null
                    return result.getLong(1)
                }
            }
        }
    }

    override fun accept(resource: String, fencingToken: Long): Boolean {
        requireResource(resource)
        require(fencingToken > 0) { "fencingToken must be > 0" }
        // accept() has no side effect besides the token row itself, so the whole attempt can be
        // re-run after losing a race (concurrent first insert, deadlock).
        return retryOnConflict {
            acceptOnce(resource, fencingToken)
        }
    }

    private fun acceptOnce(resource: String, fencingToken: Long): Boolean {
        if (dialect === JdbcLeaseDialect.MYSQL || dialect === JdbcLeaseDialect.MARIADB) {
            return acceptMySql(resource, fencingToken)
        }
        dataSource.connection.use { connection ->
            connection.prepareStatement(dialect.acceptValidatorTokenSql(tableName)).use { statement ->
                statement.setString(1, resource)
                statement.setLong(2, fencingToken)
                // The dialect-specific upsert performs the compare-and-set atomically.
                if (statement.executeUpdate() == 0) return false
                return true
            }
        }
    }

    /**
     * MySQL-compatible drivers do not agree on affected-row counts for a no-op duplicate-key
     * update, so MySQL and MariaDB use [advanceMySqlToken] instead of an upsert.
     */
    private fun acceptMySql(resource: String, fencingToken: Long): Boolean =
        dataSource.connection.use { connection ->
            connection.inManualTransaction {
                val advanced = advanceMySqlToken(connection, tableName, resource, fencingToken)
                if (advanced) connection.commit() else connection.rollback()
                advanced
            }
        }

    private fun requireResource(resource: String) { require(resource.isNotBlank()) { "resource must not be blank" } }
    private fun requireIdentifier(value: String) { requireSimpleSqlIdentifier(value) }

}

/**
 * Advances [resource]'s token to [fencingToken] on MySQL or MariaDB when it is newer, and returns
 * whether it did. Runs inside the caller's transaction, which keeps the row locked until it ends.
 *
 * An existing row is advanced with a conditional `UPDATE`, which takes the row's exclusive lock
 * directly. `INSERT IGNORE` is used only when no row was seen: on a duplicate key it takes a shared
 * lock, and upgrading that to an exclusive lock deadlocks concurrent callers, so the common case
 * (the row exists) must never go through it. Tokens only grow, so a token read without a lock
 * that is already newer or equal stays that way and rejects without waiting. Every other outcome
 * is decided by a locking conditional `UPDATE`, so equal tokens are accepted exactly once.
 */
internal fun advanceMySqlToken(connection: Connection, tableName: String, resource: String, fencingToken: Long): Boolean {
    fun conditionalUpdate(): Boolean = connection.prepareStatement(
        "UPDATE $tableName SET fencing_token = ? WHERE resource_key = ? AND fencing_token < ?",
    ).use { statement ->
        statement.setLong(1, fencingToken)
        statement.setString(2, resource)
        statement.setLong(3, fencingToken)
        statement.executeUpdate() == 1
    }
    if (conditionalUpdate()) return true
    val current = connection.prepareStatement("SELECT fencing_token FROM $tableName WHERE resource_key = ?").use { statement ->
        statement.setString(1, resource)
        statement.executeQuery().use { result -> if (result.next()) result.getLong(1) else null }
    }
    return when {
        current == null -> {
            val inserted = connection.prepareStatement(
                "INSERT IGNORE INTO $tableName (resource_key, fencing_token) VALUES (?, ?)",
            ).use { statement ->
                statement.setString(1, resource)
                statement.setLong(2, fencingToken)
                statement.executeUpdate()
            }
            // Not inserted: a concurrent caller created the row since the read; decide against it.
            inserted > 0 || conditionalUpdate()
        }
        fencingToken <= current -> false
        // Older when read: another caller may have advanced it since, so decide under the lock.
        else -> conditionalUpdate()
    }
}
