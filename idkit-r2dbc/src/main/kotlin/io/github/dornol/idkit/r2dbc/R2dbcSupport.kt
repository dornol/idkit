package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement
import java.time.Duration
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import reactor.util.retry.Retry

/** Opens a connection per subscription, runs [block], and closes the connection afterwards. */
internal fun <T : Any> ConnectionFactory.withConnection(block: (Connection) -> Mono<T>): Mono<T> =
    Mono.usingWhen(
        Mono.from<Connection>(create()),
        { connection -> block(connection) },
        { connection -> connection.close() },
    )

/**
 * Runs [block] in a transaction: commits when it completes (with or without a value) and rolls
 * back when it fails.
 */
internal fun <T : Any> ConnectionFactory.inTransaction(block: (Connection) -> Mono<T>): Mono<T> =
    withConnection { connection -> connection.inTransaction { block(connection) } }

internal fun <T : Any> Connection.inTransaction(block: () -> Mono<T>): Mono<T> =
    Mono.from(beginTransaction())
        .then(Mono.defer(block))
        .flatMap { value -> Mono.from(commitTransaction()).thenReturn(value) }
        .switchIfEmpty(Mono.defer { Mono.from(commitTransaction()).then(Mono.empty()) })
        .onErrorResume { failure -> rollbackThenFail(failure) }

/** Rolls back, keeping [failure] as the error (a rollback failure is added as suppressed). */
internal fun <T : Any> Connection.rollbackThenFail(failure: Throwable): Mono<T> =
    Mono.from(rollbackTransaction())
        .onErrorResume { rollbackFailure -> failure.addSuppressed(rollbackFailure); Mono.empty() }
        .then(Mono.error(failure))

internal fun Connection.statement(dialect: R2dbcLeaseDialect, sql: String, params: Array<out Any>): Statement =
    createStatement(dialect.render(sql)).also { statement ->
        params.forEachIndexed { index, value -> statement.bind(index, value) }
    }

internal fun Statement.rowsUpdated(): Mono<Long> =
    Flux.from(execute()).flatMap { result -> Mono.from(result.rowsUpdated) }.reduce(0L) { sum, count -> sum + count }

internal fun Connection.execute(sql: String): Mono<Long> = createStatement(sql).rowsUpdated()

internal fun Connection.update(dialect: R2dbcLeaseDialect, sql: String, vararg params: Any): Mono<Long> =
    statement(dialect, sql, params).rowsUpdated()

internal fun <T : Any> Connection.queryRows(
    dialect: R2dbcLeaseDialect,
    sql: String,
    vararg params: Any,
    mapper: (Row) -> T,
): Mono<List<T>> =
    Flux.from(statement(dialect, sql, params).execute())
        .flatMap { result -> Flux.from(result.map { row, _ -> mapper(row) }) }
        .collectList()

/** The first row mapped by [mapper], or empty. Consumes the whole result first. */
internal fun <T : Any> Connection.queryFirst(
    dialect: R2dbcLeaseDialect,
    sql: String,
    vararg params: Any,
    mapper: (Row) -> T,
): Mono<T> =
    queryRows(dialect, sql, *params, mapper = mapper).flatMap { rows -> Mono.justOrEmpty(rows.firstOrNull()) }

/** Reads a numeric column as `Long`; drivers return `Long`, `Integer`, or `BigDecimal` (Oracle). */
internal fun Row.long(index: Int): Long? = (get(index) as Number?)?.toLong()

/**
 * Waits at most [timeout] for this Mono. A timeout cancels the subscription on another thread:
 * some drivers cancel synchronously and wait for the running statement (oracle-r2dbc does), which
 * would otherwise hold the caller far beyond [timeout].
 */
internal fun <T : Any> Mono<T>.blockWithin(timeout: Duration): T? =
    cancelOn(Schedulers.boundedElastic()).block(timeout)

internal fun Duration.requirePositive(name: String) {
    require(!isNegative && !isZero) { "$name must be positive" }
}

/** Total attempts (first try included) for an operation that lost a concurrency race. */
internal const val MAX_CONFLICT_ATTEMPTS: Int = 8

/**
 * Vendor codes that mean "duplicate key" when reported with SQLState class 23. Class 23 alone also
 * covers NOT NULL, CHECK, and foreign-key violations, which fail identically on every retry.
 */
private val UNIQUE_VIOLATION_VENDOR_CODES = setOf(
    1, // Oracle ORA-00001 unique constraint violated
    1062, // MySQL/MariaDB ER_DUP_ENTRY
    2601, // SQL Server duplicate key in unique index
    2627, // SQL Server PRIMARY KEY / UNIQUE constraint violation
)

/**
 * `true` when [failure] means "another transaction won a race for the same row", so re-running
 * the whole transaction can succeed: a unique violation from a concurrent first insert, a
 * deadlock or serialization failure (SQLState class 40), or an Oracle deadlock (`61000`/ORA-00060).
 * Deterministic failures (NOT NULL, CHECK, foreign keys) are not retried.
 */
internal fun isRetryableConflict(failure: Throwable): Boolean {
    if (failure !is R2dbcException) return false
    val state = failure.sqlState.orEmpty()
    return when {
        state.startsWith("40") -> true
        state == "23505" -> true
        state.startsWith("23") -> failure.errorCode in UNIQUE_VIOLATION_VENDOR_CODES
        state == "61000" -> failure.errorCode == 60
        // SQL Server reports deadlocks as error 1205, with or without a class 40 SQLState.
        else -> failure.errorCode == 1205 && state.isEmpty()
    }
}

/** Short, jittered retries so racing callers do not retry in lockstep. */
internal fun conflictRetry(filter: (Throwable) -> Boolean): Retry =
    Retry.backoff((MAX_CONFLICT_ATTEMPTS - 1).toLong(), Duration.ofMillis(5))
        .maxBackoff(Duration.ofMillis(100))
        .jitter(0.5)
        .filter(filter)
        .onRetryExhaustedThrow { _, signal -> signal.failure() }
