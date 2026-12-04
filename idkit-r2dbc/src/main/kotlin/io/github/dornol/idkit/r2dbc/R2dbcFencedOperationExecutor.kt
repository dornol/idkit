package io.github.dornol.idkit.r2dbc

import io.github.dornol.idkit.worker.FencedOperationExecutor
import io.github.dornol.idkit.worker.FencedOperationResult
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Result
import java.time.Duration
import java.util.function.Function
import org.reactivestreams.Publisher
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/**
 * Binds fencing-token advancement and an R2DBC side effect to one transaction, so a stale worker
 * can never apply its write. Uses the same table as `idkit-jdbc`'s `JdbcFencedOperationExecutor`.
 *
 * ```kotlin
 * executor.executeWithConnection("order-42", lease.fencingToken) { connection ->
 *     connection.createStatement("UPDATE orders SET status = 'PAID' WHERE id = 42").execute()
 * }   // Mono<FencedOperationResult>
 * ```
 *
 * [executeWithConnection] never blocks and is the method to call from reactive code. The
 * [FencedOperationExecutor.execute] implementation blocks for at most [operationTimeout] and runs
 * a side effect that does not use the transaction's connection.
 *
 * @since 4.0.0
 */
class R2dbcFencedOperationExecutor @JvmOverloads constructor(
    private val connectionFactory: ConnectionFactory,
    private val dialect: R2dbcLeaseDialect = R2dbcLeaseDialect.POSTGRESQL,
    private val tableName: String = "idkit_fencing_token",
    private val operationTimeout: Duration = Duration.ofSeconds(5),
) : FencedOperationExecutor {

    private val validator = R2dbcFencingTokenValidator(connectionFactory, dialect, tableName, operationTimeout)

    /** Creates the fencing table when missing. Blocking; see [initializeAsync]. */
    fun initialize() = validator.initialize()

    /** Creates the fencing table when missing. */
    fun initializeAsync(): Mono<Void> = validator.initializeAsync()

    /**
     * Advances the fencing token for [resource] and runs [operation] in the same transaction;
     * [operation] must perform its side effect with the supplied connection. Its publisher may emit
     * the `Result`s of executed statements (`connection.createStatement(...).execute()`); they are
     * consumed here, so the statements run before the commit.
     *
     * Emits [FencedOperationResult.REJECTED_STALE] without running [operation] when the token is
     * not newer. When the token advance loses a concurrency race — two callers creating the same
     * resource row at once, or a deadlock — the transaction is rolled back and the attempt
     * retried. Only that phase is retried: once [operation] has started, any failure (including
     * one from the commit) propagates unchanged, so the side effect never runs twice.
     */
    fun executeWithConnection(
        resource: String,
        fencingToken: Long,
        operation: Function<Connection, out Publisher<*>>,
    ): Mono<FencedOperationResult> {
        require(resource.isNotBlank()) { "resource must not be blank" }
        require(fencingToken > 0) { "fencingToken must be > 0" }
        return Mono.defer { attemptOnce(resource, fencingToken, operation) }
            .retryWhen(conflictRetry { it is TokenAdvanceConflict })
            .onErrorMap(TokenAdvanceConflict::class.java) { it.cause ?: it }
    }

    override fun execute(resource: String, fencingToken: Long, operation: () -> Unit): FencedOperationResult =
        checkNotNull(executeWithConnection(resource, fencingToken) { Mono.fromRunnable<Unit>(operation) }.blockWithin(operationTimeout)) {
            "fenced operation completed without a result"
        }

    private fun attemptOnce(
        resource: String,
        fencingToken: Long,
        operation: Function<Connection, out Publisher<*>>,
    ): Mono<FencedOperationResult> = connectionFactory.withConnection { connection ->
        Mono.from(connection.beginTransaction())
            .then(
                Mono.defer { advanceToken(connection, resource, fencingToken) }
                    // Raised before the side effect: safe to roll back and run the attempt again.
                    .onErrorMap(::isRetryableConflict) { TokenAdvanceConflict(it) },
            )
            .flatMap { advanced ->
                if (!advanced) {
                    // The current token is newer or equal, including the race where another
                    // transaction inserted the row first. Never run the side effect then.
                    Mono.from(connection.rollbackTransaction()).thenReturn(FencedOperationResult.REJECTED_STALE)
                } else {
                    Flux.from(operation.apply(connection))
                        // A driver may run a statement only as its Result is consumed
                        // (r2dbc-postgresql does), so drain every Result the side effect emits.
                        .concatMap { element -> if (element is Result) drain(element) else Mono.empty() }
                        .then(Mono.from(connection.commitTransaction()))
                        .thenReturn(FencedOperationResult.APPLIED)
                }
            }
            .onErrorResume { failure -> connection.rollbackThenFail(failure) }
    }

    private fun drain(result: Result): Publisher<Any> = result.flatMap { Mono.empty<Any>() }

    /** `true` when the token was advanced, `false` when it is stale. */
    private fun advanceToken(connection: Connection, resource: String, fencingToken: Long): Mono<Boolean> {
        val upsert = dialect.advanceFencingTokenSql(tableName)
            ?: return validator.advanceMySql(connection, resource, fencingToken)
        return validator.readToken(connection, resource, lock = false)
            .map { current -> fencingToken > current }
            .defaultIfEmpty(true)
            .flatMap { newer ->
                if (!newer) Mono.just(false)
                else connection.update(dialect, upsert, resource, fencingToken).map { it > 0L }
            }
    }

    /** Marks a retryable conflict raised while advancing the token (before the side effect). */
    private class TokenAdvanceConflict(cause: Throwable) : RuntimeException(cause)
}
