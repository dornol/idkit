package io.github.dornol.idkit.r2dbc

import io.github.dornol.idkit.worker.FencingTokenValidator
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import java.time.Duration
import reactor.core.publisher.Mono

/**
 * Durable fencing validator over R2DBC: accepts only strictly newer fencing tokens per resource,
 * with an atomic, dialect-specific compare-and-set. Uses the same table as `idkit-jdbc`'s
 * `JdbcFencingTokenValidator`.
 *
 * The `*Async` methods never block and are the ones to call from reactive code. The
 * [FencingTokenValidator] methods block for at most [operationTimeout] and must not run on an
 * event-loop thread.
 *
 * @since 4.0.0
 */
class R2dbcFencingTokenValidator @JvmOverloads constructor(
    private val connectionFactory: ConnectionFactory,
    private val dialect: R2dbcLeaseDialect = R2dbcLeaseDialect.POSTGRESQL,
    private val tableName: String = "idkit_fencing_token",
    private val operationTimeout: Duration = Duration.ofSeconds(5),
) : FencingTokenValidator {

    init {
        requireSimpleSqlIdentifier(tableName)
        operationTimeout.requirePositive("operationTimeout")
    }

    /** Creates the fencing table when missing. Blocking; see [initializeAsync]. */
    fun initialize() {
        initializeAsync().blockWithin(operationTimeout)
    }

    /** Creates the fencing table when missing. */
    fun initializeAsync(): Mono<Void> =
        connectionFactory.withConnection { connection -> connection.execute(dialect.createFencingTableSql(tableName)) }
            .then()

    override fun current(resource: String): Long? = currentAsync(resource).blockWithin(operationTimeout)

    /** The last accepted token for [resource], or empty when none was accepted. */
    fun currentAsync(resource: String): Mono<Long> {
        requireResource(resource)
        return connectionFactory.withConnection { connection -> readToken(connection, resource) }
    }

    override fun accept(resource: String, fencingToken: Long): Boolean =
        acceptAsync(resource, fencingToken).blockWithin(operationTimeout) == true

    /**
     * Records [fencingToken] for [resource] when it is newer than the last accepted token and
     * emits whether it was. A lost concurrency race (a concurrent first insert, a deadlock) is
     * retried, so callers see `true` or `false` rather than a constraint error.
     */
    fun acceptAsync(resource: String, fencingToken: Long): Mono<Boolean> {
        requireResource(resource)
        require(fencingToken > 0) { "fencingToken must be > 0" }
        return Mono.defer { acceptOnce(resource, fencingToken) }
            .retryWhen(conflictRetry(::isRetryableConflict))
    }

    private fun acceptOnce(resource: String, fencingToken: Long): Mono<Boolean> {
        val upsert = dialect.advanceFencingTokenSql(tableName)
            ?: return connectionFactory.inTransaction { connection -> advanceMySql(connection, resource, fencingToken) }
        // The dialect's upsert performs the compare-and-set atomically.
        return connectionFactory.withConnection { connection ->
            connection.update(dialect, upsert, resource, fencingToken).map { it > 0L }
        }
    }

    /**
     * MySQL-compatible drivers disagree on the row count of a no-op duplicate-key update, so
     * MySQL and MariaDB do not use an upsert. Must run inside a transaction, which keeps the row
     * locked until it ends.
     *
     * An existing row is advanced with a conditional `UPDATE`, which takes the row's exclusive
     * lock directly. `INSERT IGNORE` is used only when no row was seen: on a duplicate key it takes
     * a shared lock, and upgrading that to an exclusive lock deadlocks concurrent callers, so the
     * common case (the row exists) must never go through it. Tokens only grow, so a token read
     * without a lock that is already newer or equal stays that way and rejects without waiting.
     * Every other outcome is decided by a locking conditional `UPDATE`, so equal tokens are
     * accepted exactly once.
     */
    internal fun advanceMySql(connection: Connection, resource: String, fencingToken: Long): Mono<Boolean> {
        val conditionalUpdate = Mono.defer {
            connection.update(
                dialect,
                "UPDATE $tableName SET fencing_token = ? WHERE resource_key = ? AND fencing_token < ?",
                fencingToken,
                resource,
                fencingToken,
            ).map { it == 1L }
        }
        val insertOrDecide = Mono.defer {
            connection.update(
                dialect,
                "INSERT IGNORE INTO $tableName (resource_key, fencing_token) VALUES (?, ?)",
                resource,
                fencingToken,
            ).flatMap { inserted ->
                // Not inserted: a concurrent caller created the row since the read; decide against it.
                if (inserted > 0L) Mono.just(true) else conditionalUpdate
            }
        }
        return conditionalUpdate.flatMap { advanced ->
            if (advanced) {
                Mono.just(true)
            } else {
                readToken(connection, resource)
                    .flatMap { current ->
                        // Older when read: another caller may have advanced it since, so decide under the lock.
                        if (fencingToken <= current) Mono.just(false) else conditionalUpdate
                    }
                    .switchIfEmpty(insertOrDecide)
            }
        }
    }

    internal fun readToken(connection: Connection, resource: String): Mono<Long> =
        connection.queryFirst(
            dialect,
            "SELECT fencing_token FROM $tableName WHERE resource_key = ?",
            resource,
        ) { row -> row.long(0) ?: 0L }

    private fun requireResource(resource: String) {
        require(resource.isNotBlank()) { "resource must not be blank" }
    }
}
