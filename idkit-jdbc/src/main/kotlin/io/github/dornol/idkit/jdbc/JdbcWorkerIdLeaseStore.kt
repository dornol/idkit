package io.github.dornol.idkit.jdbc

import io.github.dornol.idkit.worker.LeaseClock
import io.github.dornol.idkit.worker.SystemLeaseClock
import io.github.dornol.idkit.worker.WorkerIdLease
import io.github.dornol.idkit.worker.WorkerIdLeaseStore
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import org.slf4j.LoggerFactory

/**
 * JDBC-backed worker leases. ID generation never queries the database; only acquisition and the
 * background heartbeat use JDBC. Lease rows are pre-created, avoiding database-specific upsert
 * logic in the hot path.
 */
class JdbcWorkerIdLeaseStore(
    private val dataSource: DataSource,
    private val scheduler: ScheduledExecutorService,
    private val dialect: JdbcLeaseDialect = JdbcLeaseDialect.POSTGRESQL,
    private val tableName: String = "idkit_worker_lease",
    private val failureListener: JdbcLeaseFailureListener = JdbcLeaseFailureListener { _, _, _ -> },
    private val metrics: JdbcLeaseMetrics = NoopJdbcLeaseMetrics,
    private val clock: LeaseClock = SystemLeaseClock,
    private val clockSkewAllowanceMillis: Long = 1_000L,
    private val statementTimeoutSeconds: Int = 5,
    private val heartbeatIntervalMillis: Long? = null,
) : WorkerIdLeaseStore, AutoCloseable {

    private val log = LoggerFactory.getLogger(JdbcWorkerIdLeaseStore::class.java)

    /**
     * Metrics are observability only: a throwing sink must never change lease behavior. In
     * particular it must not escape the heartbeat task, because `scheduleAtFixedRate` silently
     * cancels a task after its first uncaught exception and the lease would then lapse.
     */
    private inline fun recordMetric(block: () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            log.warn("idkit lease metrics callback failed; ignoring", failure)
        }
    }

    private val activeLeases = ConcurrentHashMap.newKeySet<JdbcWorkerIdLease>()
    /** Set once [acquireAny] has run the table DDL; guarded by [schemaLock]. */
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
        require(statementTimeoutSeconds >= 0) { "statementTimeoutSeconds must be >= 0" }
        require(heartbeatIntervalMillis == null || heartbeatIntervalMillis > 0) {
            "heartbeatIntervalMillis must be > 0 when specified"
        }
    }

    /**
     * Verifies that the lease table, fencing column, and requested worker slots already exist.
     * This performs no DDL and is useful when schema changes are managed by Flyway/Liquibase.
     */
    fun validateSchema(workerCount: Int, datacenterId: Int = 0) {
        ensureOpen()
        require(workerCount > 0) { "workerCount must be > 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        dataSource.connection.use { connection ->
            connection.prepareLeaseStatement("SELECT fencing_token FROM $tableName WHERE 1 = 0").use {
                it.executeQuery().close()
            }
            connection.prepareLeaseStatement(
                "SELECT COUNT(*) FROM $tableName WHERE datacenter_id = ? AND worker_id >= 0 AND worker_id < ?",
            ).use { statement ->
                statement.setInt(1, datacenterId)
                statement.setInt(2, workerCount)
                statement.executeQuery().use { result ->
                    result.next()
                    val actual = result.getLong(1)
                    check(actual == workerCount.toLong()) {
                        "Expected $workerCount worker rows for datacenterId=$datacenterId, found $actual"
                    }
                }
            }
        }
    }

    /**
     * Returns reviewed SQL statements for a migration tool to apply. Values are validated and
     * rendered as numeric literals; the returned statements are not executed by this method.
     *
     * The statements create a new schema and may be re-run. MySQL and MariaDB have no
     * `ADD COLUMN IF NOT EXISTS`, so for them the fencing-column upgrade of a table created by an
     * older idkit version (`ALTER TABLE <table> ADD COLUMN fencing_token BIGINT NOT NULL DEFAULT 0`)
     * is left out; [initialize] applies it on its own.
     */
    fun migrationSql(workerCount: Int, datacenterId: Int = 0): List<String> {
        require(workerCount > 0) { "workerCount must be > 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        val create = if (dialect === JdbcLeaseDialect.MSSQL || dialect === JdbcLeaseDialect.ORACLE) {
            dialect.createTableSql.format(tableName, tableName, "${tableName}_pk")
        } else {
            dialect.createTableSql.format(tableName)
        }
        val statements = mutableListOf(create)
        if (dialect !== JdbcLeaseDialect.MYSQL) {
            dialect.addFencingTokenSql(tableName).takeIf { it.isNotBlank() }?.let(statements::add)
        }
        repeat(workerCount) { workerId ->
            statements += dialect.insertIfAbsentSql(tableName)
                .replaceFirst("?", datacenterId.toString())
                .replaceFirst("?", workerId.toString())
        }
        return statements
    }

    fun initialize(workerCount: Int, datacenterId: Int = 0) {
        ensureOpen()
        require(workerCount > 0) { "workerCount must be > 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        createTableIfMissing()
        insertMissingWorkerRows(workerCount, datacenterId)
    }

    /** DDL: creates the lease table and the fencing column when absent. Idempotent. */
    private fun createTableIfMissing() {
        dataSource.connection.use { connection ->
            val createSql = if (dialect === JdbcLeaseDialect.MSSQL || dialect === JdbcLeaseDialect.ORACLE) {
                dialect.createTableSql.format(tableName, tableName, "${tableName}_pk")
            } else {
                dialect.createTableSql.format(tableName)
            }
            connection.createStatement().use { it.execute(createSql) }
            connection.createStatement().use { statement ->
                dialect.addFencingTokenSql(tableName).takeIf { it.isNotBlank() }?.let {
                    try {
                        statement.execute(it)
                    } catch (failure: SQLException) {
                        if (!dialect.isDuplicateFencingColumn(failure)) throw failure
                    }
                }
            }
        }
    }

    /** DML only: inserts any missing worker rows for the slot range. Idempotent and cheap. */
    private fun insertMissingWorkerRows(workerCount: Int, datacenterId: Int) {
        dataSource.connection.use { connection ->
            connection.inManualTransaction {
                connection.prepareLeaseStatement(dialect.insertIfAbsentSql(tableName)).use { statement ->
                    for (workerId in 0 until workerCount) {
                        statement.setInt(1, datacenterId)
                        statement.setInt(2, workerId)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                connection.commit()
            }
        }
    }

    /** Reads one lease row for diagnostics; it does not acquire or renew the lease. */
    fun inspect(workerId: Int, datacenterId: Int): JdbcLeaseStatus? {
        require(workerId >= 0) { "workerId must be >= 0" }
        require(datacenterId >= 0) { "datacenterId must be >= 0" }
        val observedAt = effectiveClock.millis()
        dataSource.connection.use { connection ->
            connection.prepareLeaseStatement(
                "SELECT owner_token, lease_until, fencing_token FROM $tableName WHERE datacenter_id = ? AND worker_id = ?",
            ).use { statement ->
                statement.setInt(1, datacenterId)
                statement.setInt(2, workerId)
                statement.executeQuery().use { result ->
                    if (!result.next()) return null
                    val leaseUntil = result.getLong(2).let { if (result.wasNull()) null else it }
                    val fencingToken = result.getLong(3).let { if (result.wasNull()) 0L else it }
                    val rawToken = result.getString(1)
                    return JdbcLeaseStatus(
                        workerId = workerId,
                        datacenterId = datacenterId,
                        owner = rawToken?.substringBefore(':')?.takeIf { it.isNotEmpty() },
                        tokenFingerprint = rawToken?.let { Integer.toHexString(it.hashCode()) },
                        fencingToken = fencingToken,
                        leaseUntilMillis = leaseUntil,
                        observedAtMillis = observedAt,
                    )
                }
            }
        }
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
        // Phase 1: claim the row inside one short transaction. Returns null when it is taken.
        val newFencingToken: Long? = try {
            dataSource.connection.use { connection ->
                connection.inManualTransaction {
                    var currentFencingToken = 0L
                    val available = connection.prepareLeaseStatement(
                        "SELECT owner_token, lease_until, fencing_token FROM ${dialect.fromTableSql(tableName)} " +
                                "WHERE datacenter_id = ? AND worker_id = ? ${dialect.lockSuffix}"
                    ).use { statement ->
                        statement.setInt(1, datacenterId); statement.setInt(2, workerId)
                        statement.executeQuery().use { result ->
                            if (!result.next()) false
                            else {
                                currentFencingToken = result.getLong(3).let { if (result.wasNull()) 0L else it }
                                result.getString(1) == null ||
                                        (result.getLong(2) < runCatching {
                                            Math.subtractExact(now, clockSkewAllowanceMillis)
                                        }.getOrDefault(Long.MIN_VALUE) && !result.wasNull())
                            }
                        }
                    }
                    if (!available) {
                        connection.rollback()
                        null
                    } else {
                        val next = Math.addExact(currentFencingToken, 1L)
                        connection.prepareLeaseStatement(
                            "UPDATE $tableName SET owner_token = ?, lease_until = ?, fencing_token = ? " +
                                    "WHERE datacenter_id = ? AND worker_id = ?"
                        ).use { statement ->
                            statement.setString(1, token); statement.setLong(2, until); statement.setLong(3, next)
                            statement.setInt(4, datacenterId); statement.setInt(5, workerId)
                            statement.executeUpdate()
                        }
                        connection.commit()
                        next
                    }
                }
            }
        } catch (ex: Exception) {
            recordMetric { metrics.acquisitionFailed() }
            throw ex
        }
        if (newFencingToken == null) {
            recordMetric { metrics.acquisitionFailed() }
            return null
        }

        // Phase 2: the row is committed; build the local lease (starts the heartbeat). If that
        // fails, release the row so the slot is not blocked until the TTL elapses.
        return try {
            JdbcWorkerIdLease(
                workerId,
                datacenterId,
                token,
                newFencingToken,
                ttlMillis,
                until,
                heartbeatPeriod(ttlMillis),
            ).also {
                activeLeases += it
                recordMetric { metrics.acquired() }
                recordMetric { metrics.activeLeases(activeLeases.size) }
            }
        } catch (failure: RuntimeException) {
            runCatching { releaseAcquiredLease(workerId, datacenterId, token) }
                .onFailure(failure::addSuppressed)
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

    /** Binary-compatible overload kept for callers compiled against earlier versions. */
    @Deprecated("Use the overload with initializeSchema", level = DeprecationLevel.HIDDEN)
    fun acquireAny(
        workerCount: Int,
        datacenterId: Int = 0,
        owner: String,
        ttlMillis: Long = 30_000L,
        acquisitionAttempts: Int = 1,
        acquisitionRetryDelayMillis: Long = 0L,
    ): WorkerIdLease = acquireAny(
        workerCount = workerCount,
        datacenterId = datacenterId,
        owner = owner,
        ttlMillis = ttlMillis,
        acquisitionAttempts = acquisitionAttempts,
        acquisitionRetryDelayMillis = acquisitionRetryDelayMillis,
        initializeSchema = true,
    )

    /**
     * Acquires the first available worker id in `0 until workerCount`.
     *
     * @param initializeSchema when `true` (default, the historical behavior) the lease table and
     *   worker rows are created if missing. The table DDL runs at most once per store instance;
     *   missing worker rows are re-inserted (DML only) on every attempt, so rows removed at runtime
     *   are healed. Pass `false` when the schema is managed by migrations and the application's
     *   database account has no DDL privileges; combine with [validateSchema] if desired.
     */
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
            } catch (failure: Exception) {
                // Not just RuntimeException: a database outage surfaces as a checked SQLException.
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

    /**
     * Runs the table DDL at most once per store (concurrent callers wait for it), then re-inserts
     * missing worker rows on *every* call. The row step is plain DML, so rows removed while the
     * application runs (a truncate, a recreated table) are healed on the next acquisition or
     * recovery attempt instead of leaving every later attempt without a row to claim.
     */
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
            throw IllegalStateException("Interrupted while retrying JDBC worker lease acquisition", interrupted)
        }
    }

    private fun ensureOpen() {
        check(!closed.get()) { "JDBC worker lease store is already closed" }
    }

    private fun releaseAcquiredLease(workerId: Int, datacenterId: Int, token: String) {
        dataSource.connection.use { connection ->
            connection.prepareLeaseStatement(
                "UPDATE $tableName SET owner_token = NULL, lease_until = NULL WHERE datacenter_id = ? AND worker_id = ? AND owner_token = ?",
            ).use { statement ->
                statement.setInt(1, datacenterId)
                statement.setInt(2, workerId)
                statement.setString(3, token)
                statement.executeUpdate()
            }
        }
    }

    private inner class JdbcWorkerIdLease(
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
                    invalidate(IllegalStateException("JDBC worker lease TTL elapsed locally"))
                }
                return valid.get()
            }
        override val remainingTtlMillis: Long
            get() = (leaseUntilMillis - effectiveClock.millis()).coerceAtLeast(0L)

        private fun renew() {
            if (!valid.get()) return
            try {
                val until = Math.addExact(effectiveClock.millis(), ttlMillis)
                dataSource.connection.use { connection ->
                    connection.prepareLeaseStatement(
                        "UPDATE $tableName SET lease_until = ? WHERE datacenter_id = ? AND worker_id = ? AND owner_token = ?"
                    ).use { statement ->
                        statement.setLong(1, until); statement.setInt(2, datacenterId); statement.setInt(3, workerId); statement.setString(4, token)
                        if (statement.executeUpdate() != 1) {
                            // No row matched our owner token: another process took the slot (or
                            // the row was removed). Ownership loss is definitive, so fail closed
                            // immediately.
                            recordMetric { metrics.heartbeatFailed() }
                            invalidate(IllegalStateException("JDBC worker lease was lost"))
                        } else {
                            leaseUntilMillis = until
                            recordMetric { metrics.heartbeatSucceeded() }
                        }
                    }
                }
            } catch (failure: Exception) {
                recordMetric { metrics.heartbeatFailed() }
                // A connection exception does not prove that ownership was lost. Keep the lease
                // usable until the last confirmed local deadline; isValid (and this heartbeat
                // loop) will fail closed once that deadline has elapsed.
                if (remainingTtlMillis <= 0) invalidate(failure)
            }
        }

        private fun invalidate(cause: Throwable) {
            if (valid.getAndSet(false)) {
                runCatching { failureListener.onFailure(workerId, datacenterId, cause) }
                activeLeases.remove(this)
                recordMetric { metrics.activeLeases(activeLeases.size) }
            }
        }

        override fun close() {
            if (!valid.getAndSet(false)) {
                heartbeat.cancel(false)
                if (activeLeases.remove(this)) recordMetric { metrics.released() }
                recordMetric { metrics.activeLeases(activeLeases.size) }
                return
            }
            heartbeat.cancel(false)
            runCatching {
                    dataSource.connection.use { connection ->
                        connection.prepareLeaseStatement("UPDATE $tableName SET owner_token = NULL, lease_until = NULL WHERE datacenter_id = ? AND worker_id = ? AND owner_token = ?").use { statement ->
                        statement.setInt(1, datacenterId); statement.setInt(2, workerId); statement.setString(3, token); statement.executeUpdate()
                    }
                }
            }
            activeLeases.remove(this)
            recordMetric { metrics.released() }
            recordMetric { metrics.activeLeases(activeLeases.size) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeLeases.toList().forEach { it.close() }
    }

    private fun Connection.prepareLeaseStatement(sql: String): PreparedStatement =
        prepareStatement(sql).also { if (statementTimeoutSeconds > 0) it.queryTimeout = statementTimeoutSeconds }

}
