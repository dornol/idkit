package io.github.dornol.idkit.r2dbc

import io.github.dornol.idkit.worker.LeaseClock
import io.github.dornol.idkit.worker.SystemLeaseClock
import io.github.dornol.idkit.worker.WorkerIdLease
import io.github.dornol.idkit.worker.WorkerIdLeaseStore
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/**
 * R2DBC-backed worker leases, for applications that reach their database through R2DBC only.
 * ID generation never queries the database; only acquisition and the background heartbeat do.
 * The lease table matches the one `idkit-jdbc` uses, so the two stores are interchangeable.
 *
 * [WorkerIdLeaseStore] is a blocking contract, so every public method **blocks** the calling
 * thread for at most [operationTimeout] per database round trip. idkit calls it on the thread
 * that starts the application and on [scheduler]; do not call it from a reactive pipeline or an
 * event-loop thread, where Reactor rejects blocking calls.
 *
 * @param connectionFactory the database; usually a pooled `ConnectionFactory`.
 * @param scheduler runs the lease heartbeats.
 * @param operationTimeout upper bound for each blocking database round trip.
 * @param heartbeatIntervalMillis renewal period; defaults to a third of the lease TTL.
 * @since 4.0.0
 */
class R2dbcWorkerIdLeaseStore @JvmOverloads constructor(
    private val connectionFactory: ConnectionFactory,
    private val scheduler: ScheduledExecutorService,
    private val dialect: R2dbcLeaseDialect = R2dbcLeaseDialect.POSTGRESQL,
    private val tableName: String = "idkit_worker_lease",
    private val failureListener: R2dbcLeaseFailureListener = R2dbcLeaseFailureListener { _, _, _ -> },
    private val metrics: R2dbcLeaseMetrics = NoopR2dbcLeaseMetrics,
    private val clock: LeaseClock = SystemLeaseClock,
    private val clockSkewAllowanceMillis: Long = 1_000L,
    private val operationTimeout: Duration = Duration.ofSeconds(5),
    private val heartbeatIntervalMillis: Long? = null,
) : WorkerIdLeaseStore, AutoCloseable {

    private val log = LoggerFactory.getLogger(R2dbcWorkerIdLeaseStore::class.java)

    /**
     * Metrics are observability only: a throwing sink must never change lease behavior, and in
     * particular must not escape the heartbeat task, which `scheduleAtFixedRate` would cancel.
     */
    private inline fun recordMetric(block: () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            log.warn("idkit lease metrics callback failed; ignoring", failure)
        }
    }

    private val activeLeases = ConcurrentHashMap.newKeySet<R2dbcWorkerIdLease>()
    @Volatile private var tableCreated = false
    private val schemaLock = Any()
    private val closed = AtomicBoolean(false)
    /** Prevents a wall-clock rollback from extending a locally held lease. */
    private val effectiveClock = object : LeaseClock {
        private val last = AtomicLong(Long.MIN_VALUE)
        override fun millis(): Long = last.updateAndGet { maxOf(it, clock.millis()) }
    }

    init {
        requireSimpleSqlIdentifier(tableName)
        require(clockSkewAllowanceMillis >= 0) { "clockSkewAllowanceMillis must be >= 0" }
        require(!operationTimeout.isNegative && !operationTimeout.isZero) { "operationTimeout must be positive" }
        require(heartbeatIntervalMillis == null || heartbeatIntervalMillis > 0) {
            "heartbeatIntervalMillis must be > 0 when specified"
        }
    }

    /**
     * Verifies that the lease table, fencing column, and requested worker slots already exist.
     * Performs no DDL; useful when the schema is managed by Flyway or Liquibase.
     */
    fun validateSchema(workerCount: Int, datacenterId: Int = 0) {
        ensureOpen()
        require(workerCount > 0) { "workerCount must be > 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        val actual = withConnection { connection ->
            connection.queryRows("SELECT fencing_token FROM $tableName WHERE 1 = 0") { 0L }
                .then(
                    connection.queryFirst(
                        "SELECT COUNT(*) FROM $tableName WHERE datacenter_id = ? AND worker_id >= 0 AND worker_id < ?",
                        datacenterId,
                        workerCount,
                    ) { row -> (row.get(0) as Number).toLong() },
                )
        }
        check(actual == workerCount.toLong()) {
            "Expected $workerCount worker rows for datacenterId=$datacenterId, found $actual"
        }
    }

    /**
     * Returns reviewed SQL statements for a migration tool to apply to a new schema: the table
     * (with its fencing column) and the worker rows. Values are validated and rendered as numeric
     * literals; the statements are not executed by this method. A MySQL or MariaDB table created
     * by an idkit version without fencing tokens also needs
     * `ALTER TABLE <table> ADD COLUMN fencing_token BIGINT NOT NULL DEFAULT 0`, which [initialize]
     * applies on its own.
     */
    fun migrationSql(workerCount: Int, datacenterId: Int = 0): List<String> {
        require(workerCount > 0) { "workerCount must be > 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        val statements = mutableListOf(dialect.createTableSql(tableName))
        if (dialect.addFencingTokenIsIdempotent) statements += dialect.addFencingTokenSql(tableName)
        repeat(workerCount) { workerId ->
            statements += dialect.insertIfAbsentSql(tableName)
                .replaceFirst("?", datacenterId.toString())
                .replaceFirst("?", workerId.toString())
        }
        return statements
    }

    /** Creates the lease table (if missing) and the worker rows `0 until workerCount`. Idempotent. */
    fun initialize(workerCount: Int, datacenterId: Int = 0) {
        ensureOpen()
        require(workerCount > 0) { "workerCount must be > 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        createTableIfMissing()
        insertMissingWorkerRows(workerCount, datacenterId)
    }

    private fun createTableIfMissing() {
        withConnection { connection ->
            connection.execute(dialect.createTableSql(tableName))
                .then(
                    connection.execute(dialect.addFencingTokenSql(tableName))
                        .onErrorResume({ it is R2dbcException && dialect.isDuplicateFencingColumn(it) }) { Mono.empty() },
                )
                .thenReturn(Unit)
        }
    }

    private fun insertMissingWorkerRows(workerCount: Int, datacenterId: Int) {
        inTransaction { connection ->
            val statement = connection.createStatement(dialect.render(dialect.insertIfAbsentSql(tableName)))
            for (workerId in 0 until workerCount) {
                if (workerId > 0) statement.add()
                statement.bind(0, datacenterId).bind(1, workerId)
            }
            statement.rowsUpdated().thenReturn(Unit)
        }
    }

    /** Reads one lease row for diagnostics; it does not acquire or renew the lease. */
    fun inspect(workerId: Int, datacenterId: Int): R2dbcLeaseStatus? {
        require(workerId >= 0) { "workerId must be >= 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        val observedAt = effectiveClock.millis()
        val row = withConnection { connection ->
            connection.queryFirst(
                "SELECT owner_token, lease_until, fencing_token FROM $tableName WHERE datacenter_id = ? AND worker_id = ?",
                datacenterId,
                workerId,
                mapper = ::leaseRow,
            )
        } ?: return null
        return R2dbcLeaseStatus(
            workerId = workerId,
            datacenterId = datacenterId,
            owner = row.ownerToken?.substringBefore(':')?.takeIf { it.isNotEmpty() },
            tokenFingerprint = row.ownerToken?.let { Integer.toHexString(it.hashCode()) },
            fencingToken = row.fencingToken,
            leaseUntilMillis = row.leaseUntil,
            observedAtMillis = observedAt,
        )
    }

    override fun tryAcquire(workerId: Int, datacenterId: Int, owner: String, ttlMillis: Long): WorkerIdLease? {
        ensureOpen()
        require(workerId >= 0) { "workerId must be >= 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        require(owner.isNotBlank()) { "owner must not be blank" }
        require(ttlMillis > 0) { "ttlMillis must be > 0" }
        val token = "$owner:${UUID.randomUUID()}"
        val now = effectiveClock.millis()
        val until = Math.addExact(now, ttlMillis)
        val expiredBefore = runCatching { Math.subtractExact(now, clockSkewAllowanceMillis) }.getOrDefault(Long.MIN_VALUE)
        // Phase 1: claim the row inside one short transaction; empty when it is taken.
        val newFencingToken: Long? = try {
            inTransaction { connection ->
                connection.queryFirst(
                    "SELECT owner_token, lease_until, fencing_token FROM $tableName " +
                        "WHERE datacenter_id = ? AND worker_id = ? ${dialect.lockSuffix}",
                    datacenterId,
                    workerId,
                    mapper = ::leaseRow,
                )
                    .filter { it.ownerToken == null || (it.leaseUntil != null && it.leaseUntil < expiredBefore) }
                    .flatMap { row ->
                        val next = Math.addExact(row.fencingToken, 1L)
                        connection.update(
                            "UPDATE $tableName SET owner_token = ?, lease_until = ?, fencing_token = ? " +
                                "WHERE datacenter_id = ? AND worker_id = ?",
                            token, until, next, datacenterId, workerId,
                        ).thenReturn(next)
                    }
            }
        } catch (failure: Exception) {
            recordMetric { metrics.acquisitionFailed() }
            throw failure
        }
        if (newFencingToken == null) {
            recordMetric { metrics.acquisitionFailed() }
            return null
        }

        // Phase 2: the row is committed; build the local lease (starts the heartbeat). If that
        // fails, release the row so the slot is not blocked until the TTL elapses.
        return try {
            R2dbcWorkerIdLease(workerId, datacenterId, token, newFencingToken, ttlMillis, until, heartbeatPeriod(ttlMillis))
                .also {
                    activeLeases += it
                    recordMetric { metrics.acquired() }
                    recordMetric { metrics.activeLeases(activeLeases.size) }
                }
        } catch (failure: RuntimeException) {
            runCatching { release(workerId, datacenterId, token) }.onFailure(failure::addSuppressed)
            recordMetric { metrics.acquisitionFailed() }
            throw failure
        }
    }

    private fun heartbeatPeriod(ttlMillis: Long): Long {
        val period = heartbeatIntervalMillis ?: (ttlMillis / 3).coerceAtLeast(1L)
        require(period < ttlMillis) {
            "heartbeat interval ($period ms) must be shorter than the lease TTL ($ttlMillis ms)"
        }
        return period
    }

    /**
     * Acquires the first available worker id in `0 until workerCount`.
     *
     * @param initializeSchema when `true` the lease table and worker rows are created if missing.
     *   The table DDL runs at most once per store; missing worker rows are re-inserted (DML only)
     *   on every attempt, so rows removed at runtime are healed. Pass `false` when migrations own
     *   the schema; combine with [validateSchema] if desired.
     */
    @JvmOverloads
    fun acquireAny(
        workerCount: Int,
        datacenterId: Int = 0,
        owner: String,
        ttlMillis: Long = 30_000L,
        acquisitionAttempts: Int = 1,
        acquisitionRetryDelayMillis: Long = 0L,
        initializeSchema: Boolean = true,
    ): WorkerIdLease {
        ensureOpen()
        require(workerCount > 0) { "workerCount must be > 0" }
        require(acquisitionAttempts > 0) { "acquisitionAttempts must be > 0" }
        require(acquisitionRetryDelayMillis >= 0) { "acquisitionRetryDelayMillis must be >= 0" }
        var lastFailure: Throwable? = null
        repeat(acquisitionAttempts) { attempt ->
            try {
                if (initializeSchema) ensureSchemaInitialized(workerCount, datacenterId)
                for (workerId in 0 until workerCount) {
                    tryAcquire(workerId, datacenterId, owner, ttlMillis)?.let { return it }
                }
            } catch (failure: RuntimeException) {
                lastFailure = failure
            }
            if (attempt + 1 < acquisitionAttempts) sleepBeforeAcquisitionRetry(acquisitionRetryDelayMillis)
        }
        throw IllegalStateException(
            "No worker identity is available or the lease backend did not recover: " +
                "datacenterId=$datacenterId, workerCount=$workerCount",
            lastFailure,
        )
    }

    private fun ensureSchemaInitialized(workerCount: Int, datacenterId: Int) {
        if (!tableCreated) {
            synchronized(schemaLock) {
                if (!tableCreated) {
                    createTableIfMissing()
                    tableCreated = true
                }
            }
        }
        insertMissingWorkerRows(workerCount, datacenterId)
    }

    private fun sleepBeforeAcquisitionRetry(delayMillis: Long) {
        if (delayMillis == 0L) return
        try {
            Thread.sleep(delayMillis)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while retrying R2DBC worker lease acquisition", interrupted)
        }
    }

    private fun ensureOpen() {
        check(!closed.get()) { "R2DBC worker lease store is already closed" }
    }

    private fun release(workerId: Int, datacenterId: Int, token: String) {
        withConnection { connection ->
            connection.update(
                "UPDATE $tableName SET owner_token = NULL, lease_until = NULL " +
                    "WHERE datacenter_id = ? AND worker_id = ? AND owner_token = ?",
                datacenterId, workerId, token,
            )
        }
    }

    private inner class R2dbcWorkerIdLease(
        override val workerId: Int,
        override val datacenterId: Int,
        private val token: String,
        override val fencingToken: Long,
        private val ttlMillis: Long,
        initialLeaseUntilMillis: Long,
        heartbeatPeriodMillis: Long,
    ) : WorkerIdLease {
        private val valid = AtomicBoolean(true)
        @Volatile private var leaseUntilMillis = initialLeaseUntilMillis
        private val heartbeat = scheduler.scheduleAtFixedRate(
            { renew() },
            heartbeatPeriodMillis,
            heartbeatPeriodMillis,
            TimeUnit.MILLISECONDS,
        )
        override val isValid: Boolean
            get() {
                if (valid.get() && remainingTtlMillis <= 0) {
                    invalidate(IllegalStateException("R2DBC worker lease TTL elapsed locally"))
                }
                return valid.get()
            }
        override val remainingTtlMillis: Long
            get() = (leaseUntilMillis - effectiveClock.millis()).coerceAtLeast(0L)

        private fun renew() {
            if (!valid.get()) return
            try {
                val until = Math.addExact(effectiveClock.millis(), ttlMillis)
                val stillOwned = withConnection { connection ->
                    connection.update(
                        "UPDATE $tableName SET lease_until = ? WHERE datacenter_id = ? AND worker_id = ? AND owner_token = ?",
                        until, datacenterId, workerId, token,
                    ).flatMap { updated ->
                        // MySQL-family drivers may count only rows whose value changed. Confirm a
                        // zero count by reading the owner before treating the lease as lost.
                        if (updated > 0L) Mono.just(true) else ownsRow(connection)
                    }
                } ?: false
                if (stillOwned) {
                    leaseUntilMillis = until
                    recordMetric { metrics.heartbeatSucceeded() }
                } else {
                    // Another process took the slot (or the row was removed): ownership loss is
                    // definitive, so fail closed immediately.
                    recordMetric { metrics.heartbeatFailed() }
                    invalidate(IllegalStateException("R2DBC worker lease was lost"))
                }
            } catch (failure: Exception) {
                recordMetric { metrics.heartbeatFailed() }
                // A connection error does not prove that ownership was lost. Keep the lease usable
                // until the last confirmed local deadline.
                if (remainingTtlMillis <= 0) invalidate(failure)
            }
        }

        private fun ownsRow(connection: Connection): Mono<Boolean> =
            connection.queryFirst(
                "SELECT owner_token FROM $tableName WHERE datacenter_id = ? AND worker_id = ?",
                datacenterId,
                workerId,
            ) { row -> row.get(0, String::class.java).orEmpty() }
                .map { it == token }
                .defaultIfEmpty(false)

        private fun invalidate(cause: Throwable) {
            if (valid.getAndSet(false)) {
                runCatching { failureListener.onFailure(workerId, datacenterId, cause) }
                activeLeases.remove(this)
                recordMetric { metrics.activeLeases(activeLeases.size) }
            }
        }

        override fun close() {
            heartbeat.cancel(false)
            if (valid.getAndSet(false)) {
                runCatching { release(workerId, datacenterId, token) }
                activeLeases.remove(this)
                recordMetric { metrics.released() }
            } else if (activeLeases.remove(this)) {
                recordMetric { metrics.released() }
            }
            recordMetric { metrics.activeLeases(activeLeases.size) }
        }
    }

    /** Releases every lease this store still holds. Later calls are no-ops. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeLeases.toList().forEach { it.close() }
    }

    // --- R2DBC plumbing ------------------------------------------------------------------------

    private class LeaseRow(val ownerToken: String?, val leaseUntil: Long?, val fencingToken: Long)

    private fun leaseRow(row: Row) = LeaseRow(
        ownerToken = row.get(0, String::class.java),
        leaseUntil = (row.get(1) as Number?)?.toLong(),
        fencingToken = (row.get(2) as Number?)?.toLong() ?: 0L,
    )

    /** Opens a connection, runs [block], closes the connection, and waits for the result. */
    private fun <T : Any> withConnection(block: (Connection) -> Mono<T>): T? =
        Mono.usingWhen(
            Mono.from<Connection>(connectionFactory.create()),
            { connection -> block(connection) },
            { connection -> connection.close() },
        ).block(operationTimeout)

    /**
     * Runs [block] in a transaction: commits when it completes (with or without a value) and
     * rolls back when it fails.
     */
    private fun <T : Any> inTransaction(block: (Connection) -> Mono<T>): T? = withConnection { connection ->
        Mono.from(connection.beginTransaction())
            .then(Mono.defer { block(connection) })
            .flatMap { value -> Mono.from(connection.commitTransaction()).thenReturn(value) }
            .switchIfEmpty(Mono.defer { Mono.from(connection.commitTransaction()).then(Mono.empty()) })
            .onErrorResume { failure ->
                Mono.from(connection.rollbackTransaction())
                    .onErrorResume { rollbackFailure -> failure.addSuppressed(rollbackFailure); Mono.empty() }
                    .then(Mono.error(failure))
            }
    }

    private fun Connection.statement(sql: String, params: Array<out Any>): Statement =
        createStatement(dialect.render(sql)).also { statement ->
            params.forEachIndexed { index, value -> statement.bind(index, value) }
        }

    private fun Statement.rowsUpdated(): Mono<Long> =
        Flux.from(execute()).flatMap { result -> Mono.from(result.rowsUpdated) }.reduce(0L) { sum, count -> sum + count }

    private fun Connection.execute(sql: String): Mono<Long> = createStatement(sql).rowsUpdated()

    private fun Connection.update(sql: String, vararg params: Any): Mono<Long> = statement(sql, params).rowsUpdated()

    private fun <T : Any> Connection.queryRows(sql: String, vararg params: Any, mapper: (Row) -> T): Mono<List<T>> =
        Flux.from(statement(sql, params).execute())
            .flatMap { result -> Flux.from(result.map { row, _ -> mapper(row) }) }
            .collectList()

    /** The first row mapped by [mapper], or empty. Consumes the whole result first. */
    private fun <T : Any> Connection.queryFirst(sql: String, vararg params: Any, mapper: (Row) -> T): Mono<T> =
        queryRows(sql, *params, mapper = mapper).flatMap { rows -> Mono.justOrEmpty(rows.firstOrNull()) }
}
