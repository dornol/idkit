package io.github.dornol.idkit.r2dbc

import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.github.dornol.idkit.worker.FencedOperationResult
import io.github.dornol.idkit.worker.LeaseClock
import io.github.dornol.idkit.worker.StaleFencingTokenException
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Closeable
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import io.r2dbc.spi.R2dbcNonTransientResourceException
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.reactivestreams.Publisher
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

open class PostgresR2dbcWorkerIdLeaseStoreIntegrationTest : R2dbcWorkerIdLeaseStoreContract() {
    override val dialect = R2dbcLeaseDialect.POSTGRESQL

    override fun startDatabase(): ConnectionFactoryOptions {
        val container = start(
            GenericContainer(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_DB", "idkit")
                .withEnv("POSTGRES_USER", "idkit")
                .withEnv("POSTGRES_PASSWORD", "idkit")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2)),
        )
        return ConnectionFactoryOptions.parse("r2dbc:postgresql://idkit:idkit@${container.host}:${container.getMappedPort(5432)}/idkit")
    }
}

class MySqlR2dbcWorkerIdLeaseStoreIntegrationTest : R2dbcWorkerIdLeaseStoreContract() {
    override val dialect = R2dbcLeaseDialect.MYSQL

    override fun startDatabase(): ConnectionFactoryOptions {
        val container = start(
            GenericContainer(DockerImageName.parse("mysql:8.4"))
                .withEnv("MYSQL_DATABASE", "idkit")
                .withEnv("MYSQL_USER", "idkit")
                .withEnv("MYSQL_PASSWORD", "idkit")
                .withEnv("MYSQL_ROOT_PASSWORD", "root")
                .withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*port: 3306(\\s.*)?", 1)),
        )
        return ConnectionFactoryOptions.parse("r2dbc:mysql://idkit:idkit@${container.host}:${container.getMappedPort(3306)}/idkit")
    }
}

class MariaDbR2dbcWorkerIdLeaseStoreIntegrationTest : R2dbcWorkerIdLeaseStoreContract() {
    override val dialect = R2dbcLeaseDialect.MARIADB

    override fun startDatabase(): ConnectionFactoryOptions {
        val container = start(
            GenericContainer(DockerImageName.parse("mariadb:11.8"))
                .withEnv("MARIADB_DATABASE", "idkit")
                .withEnv("MARIADB_USER", "idkit")
                .withEnv("MARIADB_PASSWORD", "idkit")
                .withEnv("MARIADB_ROOT_PASSWORD", "root")
                .withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*port: 3306(\\s.*)?", 1)),
        )
        return ConnectionFactoryOptions.parse("r2dbc:mariadb://idkit:idkit@${container.host}:${container.getMappedPort(3306)}/idkit")
    }
}

class MsSqlR2dbcWorkerIdLeaseStoreIntegrationTest : R2dbcWorkerIdLeaseStoreContract() {
    override val dialect = R2dbcLeaseDialect.MSSQL

    override fun startDatabase(): ConnectionFactoryOptions {
        val container = start(
            GenericContainer(DockerImageName.parse("mcr.microsoft.com/mssql/server:2022-latest"))
                .withEnv("ACCEPT_EULA", "Y")
                .withEnv("MSSQL_SA_PASSWORD", MSSQL_PASSWORD)
                .withEnv("MSSQL_PID", "Developer")
                .withExposedPorts(1433)
                .waitingFor(Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)),
        )
        return ConnectionFactoryOptions.builder()
            .option(ConnectionFactoryOptions.DRIVER, "mssql")
            .option(ConnectionFactoryOptions.HOST, container.host)
            .option(ConnectionFactoryOptions.PORT, container.getMappedPort(1433))
            .option(ConnectionFactoryOptions.DATABASE, "master")
            .option(ConnectionFactoryOptions.USER, "sa")
            .option(ConnectionFactoryOptions.PASSWORD, MSSQL_PASSWORD)
            .build()
    }

    private companion object {
        const val MSSQL_PASSWORD = "IdkitTest_1234!"
    }
}

class OracleR2dbcWorkerIdLeaseStoreIntegrationTest : R2dbcWorkerIdLeaseStoreContract() {
    override val dialect = R2dbcLeaseDialect.ORACLE

    override fun startDatabase(): ConnectionFactoryOptions {
        val container = start(
            GenericContainer(DockerImageName.parse("gvenzl/oracle-xe:21-slim-faststart"))
                .withEnv("ORACLE_PASSWORD", ORACLE_PASSWORD)
                .withExposedPorts(1521)
                .waitingFor(Wait.forLogMessage(".*DATABASE IS READY TO USE.*", 1))
                .withStartupTimeout(Duration.ofMinutes(5)),
        )
        return ConnectionFactoryOptions.builder()
            .option(ConnectionFactoryOptions.DRIVER, "oracle")
            .option(ConnectionFactoryOptions.HOST, container.host)
            .option(ConnectionFactoryOptions.PORT, container.getMappedPort(1521))
            .option(ConnectionFactoryOptions.DATABASE, "XEPDB1")
            .option(ConnectionFactoryOptions.USER, "system")
            .option(ConnectionFactoryOptions.PASSWORD, ORACLE_PASSWORD)
            .build()
    }

    override val probeSql = "SELECT 1 FROM DUAL"

    // Oracle has no BIGINT.
    override fun legacyLeaseTableSql(table: String) =
        "CREATE TABLE $table (datacenter_id NUMBER(10) NOT NULL, worker_id NUMBER(10) NOT NULL, " +
            "owner_token VARCHAR2(512), lease_until NUMBER(19), PRIMARY KEY (datacenter_id, worker_id))"

    private companion object {
        const val ORACLE_PASSWORD = "IdkitTest_1234!"
    }
}

/**
 * The same contract through an r2dbc-pool `ConnectionPool`, as applications run it: pooled
 * connections are reused across heartbeats and transactions, so state a store leaves on a
 * connection (an open transaction, auto-commit off) would leak into the next use.
 */
class PooledPostgresR2dbcWorkerIdLeaseStoreIntegrationTest : PostgresR2dbcWorkerIdLeaseStoreIntegrationTest() {
    private val driverConnections = AtomicInteger()

    override fun connect(options: ConnectionFactoryOptions): ConnectionFactory {
        val driver = ConnectionFactories.get(options)
        val counting = object : ConnectionFactory {
            override fun create(): Publisher<out Connection> =
                Mono.defer { driverConnections.incrementAndGet(); Mono.from(driver.create()) }
            override fun getMetadata(): ConnectionFactoryMetadata = driver.metadata
        }
        return ConnectionPool(
            ConnectionPoolConfiguration.builder(counting)
                .initialSize(0)
                .maxSize(20)
                .maxAcquireTime(Duration.ofSeconds(30))
                .build(),
        )
    }

    @Test
    fun `sequential operations reuse one pooled connection and return it`() {
        val metrics = (connectionFactory as ConnectionPool).metrics.orElseThrow()
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val store = R2dbcWorkerIdLeaseStore(connectionFactory, scheduler, dialect, tableName = "idkit_r2dbc_pool_reuse")
            store.initialize(workerCount = 2)
            val before = driverConnections.get()
            repeat(20) {
                val lease = checkNotNull(store.tryAcquire(0, 0, "pool-$it", 60_000))
                lease.close()
                store.inspect(0, 0)
            }
            assertTrue(driverConnections.get() - before <= 1, "opened ${driverConnections.get() - before} connections")
            assertEquals(0, metrics.acquiredSize(), "every connection must be returned to the pool")
        } finally {
            scheduler.shutdownNow()
        }
    }
}

/** The lease and fencing behavior every supported database must provide; one subclass per dialect. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class R2dbcWorkerIdLeaseStoreContract {
    protected abstract val dialect: R2dbcLeaseDialect

    /** Starts the database and returns how to connect to it. */
    protected abstract fun startDatabase(): ConnectionFactoryOptions

    /** A query any session of this database can run; used to tell when logins are accepted. */
    protected open val probeSql = "SELECT 1"

    /** Builds the factory the tests use; subclasses may put a pool in front of the driver. */
    protected open fun connect(options: ConnectionFactoryOptions): ConnectionFactory = ConnectionFactories.get(options)

    /** A lease table as idkit versions without fencing tokens created it. */
    protected open fun legacyLeaseTableSql(table: String) =
        "CREATE TABLE $table (datacenter_id INTEGER NOT NULL, worker_id INTEGER NOT NULL, " +
            "owner_token VARCHAR(512), lease_until BIGINT, PRIMARY KEY (datacenter_id, worker_id))"

    private val containers = mutableListOf<GenericContainer<*>>()
    protected lateinit var connectionFactory: ConnectionFactory
    private lateinit var scheduler: ScheduledExecutorService
    private val tableCounter = AtomicInteger()

    protected fun start(container: GenericContainer<*>): GenericContainer<*> {
        container.start()
        containers += container
        return container
    }

    @BeforeAll
    fun startContainer() {
        val available = runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
        if (!available && System.getProperty("idkit.requireIntegrationTests").toBoolean()) {
            error("Docker is required for R2DBC integration tests")
        }
        assumeTrue(available, "Docker is unavailable; skipping R2DBC integration tests")
        val options = startDatabase()
        awaitLogins(ConnectionFactories.get(options))
        connectionFactory = connect(options)
        scheduler = Executors.newScheduledThreadPool(4)
    }

    /**
     * A ready log line does not mean logins work yet: SQL Server logs it and then rejects `sa`
     * for a moment while it finishes its first start. Wait until a session runs [probeSql].
     */
    private fun awaitLogins(driver: ConnectionFactory, timeout: Duration = Duration.ofMinutes(2)) {
        val deadline = System.nanoTime() + timeout.toNanos()
        var last: Throwable? = null
        while (System.nanoTime() < deadline) {
            val probe = runCatching {
                Mono.usingWhen(
                    Mono.from(driver.create()),
                    { connection -> Flux.from(connection.createStatement(probeSql).execute()).flatMap { Flux.from(it.rowsUpdated) }.then() },
                    { connection -> connection.close() },
                ).block(Duration.ofSeconds(10))
            }
            if (probe.isSuccess) return
            last = probe.exceptionOrNull()
            Thread.sleep(500)
        }
        throw IllegalStateException("database did not accept logins within $timeout", last)
    }

    @AfterAll
    fun stopContainer() {
        if (::scheduler.isInitialized) scheduler.shutdownNow()
        (if (::connectionFactory.isInitialized) connectionFactory as? Closeable else null)
            ?.let { Mono.from(it.close()).block(Duration.ofSeconds(10)) }
        containers.asReversed().forEach { it.stop() }
    }

    /** A fresh table per test, so tests never share rows. */
    private fun newTable() = "idkit_r2dbc_lease_${tableCounter.incrementAndGet()}"

    private fun store(
        table: String = newTable(),
        factory: ConnectionFactory = connectionFactory,
        clock: LeaseClock? = null,
        metrics: R2dbcLeaseMetrics = NoopR2dbcLeaseMetrics,
        failureListener: R2dbcLeaseFailureListener = R2dbcLeaseFailureListener { _, _, _ -> },
        clockSkewAllowanceMillis: Long = 1_000L,
        heartbeatIntervalMillis: Long? = null,
        operationTimeout: Duration = Duration.ofSeconds(5),
        scheduler: ScheduledExecutorService = this.scheduler,
    ) = if (clock == null) {
        R2dbcWorkerIdLeaseStore(
            connectionFactory = factory, scheduler = scheduler, dialect = dialect, tableName = table,
            failureListener = failureListener, metrics = metrics,
            clockSkewAllowanceMillis = clockSkewAllowanceMillis, operationTimeout = operationTimeout,
            heartbeatIntervalMillis = heartbeatIntervalMillis,
        )
    } else {
        R2dbcWorkerIdLeaseStore(
            connectionFactory = factory, scheduler = scheduler, dialect = dialect, tableName = table,
            failureListener = failureListener, metrics = metrics, clock = clock,
            clockSkewAllowanceMillis = clockSkewAllowanceMillis, operationTimeout = operationTimeout,
            heartbeatIntervalMillis = heartbeatIntervalMillis,
        )
    }

    /** Runs raw SQL outside the store and returns the affected row count. */
    private fun sql(statement: String): Long = Mono.usingWhen(
        Mono.from<Connection>(connectionFactory.create()),
        { connection ->
            Flux.from(connection.createStatement(statement).execute())
                .flatMap { Mono.from(it.rowsUpdated) }
                .reduce(0L) { a, b -> a + b }
        },
        { connection -> connection.close() },
    ).block(Duration.ofSeconds(10))!!

    private fun eventually(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue(condition(), "condition not met within $timeoutMillis ms")
    }

    /** A factory that fails every new connection while [failing] is set. */
    private fun failingFactory(failing: AtomicBoolean) = object : ConnectionFactory {
        override fun create(): Publisher<out Connection> =
            if (failing.get()) Mono.error(R2dbcNonTransientResourceException("injected connection failure"))
            else connectionFactory.create()

        override fun getMetadata(): ConnectionFactoryMetadata = connectionFactory.metadata
    }

    private class CountingMetrics : R2dbcLeaseMetrics {
        val acquired = AtomicInteger()
        val acquisitionFailed = AtomicInteger()
        val heartbeatSucceeded = AtomicInteger()
        val heartbeatFailed = AtomicInteger()
        val released = AtomicInteger()
        val active = AtomicInteger(-1)
        override fun acquired() { acquired.incrementAndGet() }
        override fun acquisitionFailed() { acquisitionFailed.incrementAndGet() }
        override fun heartbeatSucceeded() { heartbeatSucceeded.incrementAndGet() }
        override fun heartbeatFailed() { heartbeatFailed.incrementAndGet() }
        override fun released() { released.incrementAndGet() }
        override fun activeLeases(count: Int) { active.set(count) }
    }

    // --- Schema --------------------------------------------------------------------------------

    @Test
    fun `initialize creates the table and rows and is idempotent`() {
        val store = store()
        store.initialize(4, 1)
        store.initialize(4, 1)
        store.validateSchema(4, 1)
        assertNotNull(store.inspect(3, 1))
        assertNull(store.inspect(4, 1))
    }

    @Test
    fun `validateSchema fails on missing rows or a missing table`() {
        val table = newTable()
        val store = store(table)
        assertThrows<RuntimeException> { store.validateSchema(2, 0) }
        store.initialize(2, 0)
        val failure = assertThrows<IllegalStateException> { store.validateSchema(3, 0) }
        assertTrue(failure.message!!.contains("found 2"), failure.message)
    }

    @Test
    fun `migrationSql creates a schema that validates`() {
        val table = newTable()
        val store = store(table)
        val statements = store.migrationSql(3, 5)
        statements.forEach(::sql)
        // A migration tool may re-run the script against an existing schema.
        statements.filterNot { it.startsWith("ALTER") }.forEach(::sql)
        store.validateSchema(3, 5)
        val lease = checkNotNull(store.tryAcquire(2, 5, "migrated", 5_000)) { "the last seeded worker is free" }
        assertEquals(1L, lease.fencingToken, "migrated rows start without a token")
        lease.close()
        assertNull(store.tryAcquire(3, 5, "migrated", 5_000), "no row is seeded past workerCount")
        assertNull(store.tryAcquire(0, 4, "migrated", 5_000), "no row is seeded for another datacenter")
    }

    @Test
    fun `initialize adds the fencing column to a table from an older idkit`() {
        val table = newTable()
        sql(legacyLeaseTableSql(table))
        val store = store(table)
        store.initialize(1, 0)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "upgraded", 5_000)!!
        assertEquals(1L, lease.fencingToken)
        lease.close()
    }

    // --- Acquisition ---------------------------------------------------------------------------

    @Test
    fun `acquire is exclusive and the fencing token grows with every owner`() {
        val store = store()
        store.initialize(1, 0)
        val first = store.tryAcquire(0, 0, "first", 5_000)!!
        assertNull(store.tryAcquire(0, 0, "second", 5_000))
        assertEquals(1L, first.fencingToken)
        first.close()
        val second = store.tryAcquire(0, 0, "second", 5_000)!!
        assertEquals(2L, second.fencingToken)
        assertEquals("second", store.inspect(0, 0)!!.owner)
        second.close()
    }

    @Test
    fun `tryAcquire returns null for a missing row`() {
        val store = store()
        store.initialize(1, 0)
        assertNull(store.tryAcquire(5, 0, "missing", 5_000))
    }

    @Test
    fun `concurrent acquisition assigns each worker to at most one owner`() {
        val store = store()
        store.initialize(4, 0)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll((0 until 8).map { index ->
                Callable { runCatching { store.acquireAny(4, 0, "owner-$index", 10_000) }.getOrNull() }
            }).map { it.get(30, TimeUnit.SECONDS) }
            val leases = results.filterNotNull()
            assertEquals(4, leases.size)
            assertEquals(4, leases.map { it.workerId }.toSet().size)
            leases.forEach(WorkerIdLease::close)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `acquireAny retries until an occupied worker is released`() {
        val store = store()
        store.initialize(1, 0)
        val occupied = store.tryAcquire(0, 0, "occupied", 10_000)!!
        scheduler.schedule({ occupied.close() }, 150, TimeUnit.MILLISECONDS)
        val acquired = store.acquireAny(
            workerCount = 1, owner = "retrying", ttlMillis = 5_000,
            acquisitionAttempts = 10, acquisitionRetryDelayMillis = 100,
        )
        assertEquals("retrying", store.inspect(0, 0)!!.owner)
        acquired.close()
    }

    @Test
    fun `acquireAny without schema initialization fails on a missing table`() {
        val store = store()
        val failure = assertThrows<IllegalStateException> {
            store.acquireAny(workerCount = 1, owner = "no-ddl", initializeSchema = false)
        }
        assertNotNull(failure.cause)
    }

    @Test
    fun `acquireAny re-creates worker rows removed at runtime`() {
        val table = newTable()
        val store = store(table)
        store.acquireAny(workerCount = 2, owner = "first").close()
        sql("DELETE FROM $table")
        val lease = store.acquireAny(workerCount = 2, owner = "healed")
        assertEquals(0, lease.workerId)
        lease.close()
    }

    @Test
    fun `an expired lease can be taken over and the stale owner cannot release it`() {
        val table = newTable()
        val now = AtomicLong(1_000_000L)
        val clock = LeaseClock { now.get() }
        val staleStore = store(table, clock = clock, clockSkewAllowanceMillis = 0, heartbeatIntervalMillis = 999)
        staleStore.initialize(1, 0)
        val stale = staleStore.tryAcquire(0, 0, "stale", 1_000)!!
        val newStore = store(table, clock = LeaseClock { now.get() + 5_000 }, clockSkewAllowanceMillis = 0)
        val fresh = newStore.tryAcquire(0, 0, "fresh", 30_000)!!
        assertEquals(stale.fencingToken + 1, fresh.fencingToken)
        stale.close()
        assertEquals("fresh", newStore.inspect(0, 0)!!.owner)
        fresh.close()
    }

    @Test
    fun `the clock skew allowance delays takeover of an expired lease`() {
        val table = newTable()
        val now = AtomicLong(1_000_000L)
        val holder = store(table, clock = { now.get() }, heartbeatIntervalMillis = 999)
        holder.initialize(1, 0)
        holder.tryAcquire(0, 0, "holder", 1_000)!!
        val contender = store(table, clock = { now.get() + 1_500 }, clockSkewAllowanceMillis = 1_000)
        assertNull(contender.tryAcquire(0, 0, "contender", 1_000))
        val late = store(table, clock = { now.get() + 2_500 }, clockSkewAllowanceMillis = 1_000)
        late.tryAcquire(0, 0, "late", 1_000)!!.close()
    }

    // --- Heartbeat -----------------------------------------------------------------------------

    @Test
    fun `heartbeat keeps the lease alive beyond its initial TTL`() {
        val store = store()
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "heartbeat", 900)!!
        Thread.sleep(1_500)
        assertTrue(lease.isValid)
        assertNull(store.tryAcquire(0, 0, "other", 900))
        lease.close()
    }

    @Test
    fun `a renewal that does not change the row keeps the lease`() {
        // A frozen clock makes every renewal write the same lease_until. MySQL-family drivers can
        // report such an UPDATE as zero changed rows; that must not read as a lost lease.
        val metrics = CountingMetrics()
        val store = store(clock = { 5_000_000L }, metrics = metrics, heartbeatIntervalMillis = 25)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "frozen", 60_000)!!
        eventually { metrics.heartbeatSucceeded.get() >= 4 }
        assertTrue(lease.isValid)
        assertEquals(0, metrics.heartbeatFailed.get())
        lease.close()
    }

    @Test
    fun `ownership loss invalidates the lease on the first heartbeat`() {
        val table = newTable()
        val failures = CopyOnWriteArrayList<Throwable>()
        val store = store(
            table,
            failureListener = { _, _, cause -> failures += cause },
            heartbeatIntervalMillis = 200,
        )
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "victim", 30_000)!!
        sql("UPDATE $table SET owner_token = 'thief:token' WHERE worker_id = 0")
        eventually { !lease.isValid }
        Thread.sleep(200)
        assertEquals(1, failures.size)
        assertTrue(failures.single().message!!.contains("lost"), failures.single().message)
        lease.close()
        assertEquals("thief", store.inspect(0, 0)!!.owner)
    }

    @Test
    fun `a removed row invalidates the lease`() {
        val table = newTable()
        val store = store(table, heartbeatIntervalMillis = 50)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "removed", 30_000)!!
        sql("DELETE FROM $table")
        eventually { !lease.isValid }
        lease.close()
    }

    @Test
    fun `heartbeat tolerates a transient outage until the local deadline`() {
        val failing = AtomicBoolean(false)
        val failures = CopyOnWriteArrayList<Throwable>()
        val store = store(
            factory = failingFactory(failing),
            failureListener = { _, _, cause -> failures += cause },
            heartbeatIntervalMillis = 100,
        )
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "outage", 1_500)!!
        failing.set(true)
        Thread.sleep(500)
        assertTrue(lease.isValid, "a transient failure must not invalidate the lease before its deadline")
        assertTrue(failures.isEmpty())
        eventually(timeoutMillis = 3_000) { !lease.isValid }
        assertEquals(1, failures.size)
        failing.set(false)
        lease.close()
    }

    @Test
    fun `a recovered backend resumes renewal`() {
        val failing = AtomicBoolean(false)
        val metrics = CountingMetrics()
        val store = store(factory = failingFactory(failing), metrics = metrics, heartbeatIntervalMillis = 100)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "flaky", 2_000)!!
        failing.set(true)
        eventually { metrics.heartbeatFailed.get() >= 2 }
        failing.set(false)
        val succeededBefore = metrics.heartbeatSucceeded.get()
        eventually { metrics.heartbeatSucceeded.get() > succeededBefore }
        Thread.sleep(2_200)
        assertTrue(lease.isValid)
        lease.close()
    }

    @Test
    fun `the lease becomes invalid locally once its deadline passes`() {
        val now = AtomicLong(System.currentTimeMillis())
        val store = store(clock = { now.get() }, heartbeatIntervalMillis = 999)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "deadline", 1_000)!!
        assertTrue(lease.isValid)
        now.addAndGet(1_001)
        assertFalse(lease.isValid)
        assertEquals(0L, lease.remainingTtlMillis)
        lease.close()
    }

    @Test
    fun `a backward wall clock cannot extend a local lease`() {
        val now = AtomicLong(10_000L)
        val store = store(clock = { now.get() }, heartbeatIntervalMillis = 999)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "rollback", 1_000)!!
        now.set(9_000L)
        assertTrue(lease.isValid)
        now.set(11_001L)
        assertFalse(lease.isValid)
        lease.close()
    }

    // --- Release and close ---------------------------------------------------------------------

    @Test
    fun `inspect reports ownership and release`() {
        val store = store()
        store.initialize(1, 0)
        assertFalse(store.inspect(0, 0)!!.isHeld)
        val lease = store.tryAcquire(0, 0, "inspect", 5_000)!!
        val held = store.inspect(0, 0)!!
        assertTrue(held.isHeld)
        assertEquals("inspect", held.owner)
        assertNotNull(held.tokenFingerprint)
        assertTrue(held.remainingTtlMillis > 0)
        assertEquals(1L, held.fencingToken)
        lease.close()
        lease.close()
        val released = store.inspect(0, 0)!!
        assertFalse(released.isHeld)
        assertNull(released.owner)
        assertEquals(1L, released.fencingToken)
    }

    @Test
    fun `closing the store releases every lease and rejects later calls`() {
        val metrics = CountingMetrics()
        val store = store(metrics = metrics)
        store.initialize(2, 0)
        val first = store.tryAcquire(0, 0, "a", 30_000)!!
        val second = store.tryAcquire(1, 0, "b", 30_000)!!
        assertEquals(2, metrics.active.get())
        store.close()
        store.close()
        assertFalse(first.isValid)
        assertFalse(second.isValid)
        assertEquals(2, metrics.released.get())
        assertEquals(0, metrics.active.get())
        assertFalse(store.inspect(0, 0)!!.isHeld)
        assertThrows<IllegalStateException> { store.tryAcquire(0, 0, "late", 1_000) }
        assertThrows<IllegalStateException> { store.initialize(1, 0) }
    }

    @Test
    fun `a failed heartbeat registration releases the acquired row`() {
        val stopped = Executors.newSingleThreadScheduledExecutor().also { it.shutdown() }
        val table = newTable()
        store(table).initialize(1, 0)
        val metrics = CountingMetrics()
        val store = store(table, scheduler = stopped, metrics = metrics)
        assertThrows<RuntimeException> { store.tryAcquire(0, 0, "rejected", 5_000) }
        assertFalse(store.inspect(0, 0)!!.isHeld)
        assertEquals(1, metrics.acquisitionFailed.get())
        assertEquals(0, metrics.acquired.get())
    }

    // --- Metrics, timeouts, generators ---------------------------------------------------------

    @Test
    fun `metrics follow acquisition, renewal, and release`() {
        val metrics = CountingMetrics()
        val store = store(metrics = metrics, heartbeatIntervalMillis = 50)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "metered", 30_000)!!
        assertNull(store.tryAcquire(0, 0, "blocked", 30_000))
        assertEquals(1, metrics.acquired.get())
        assertEquals(1, metrics.acquisitionFailed.get())
        assertEquals(1, metrics.active.get())
        eventually { metrics.heartbeatSucceeded.get() >= 2 }
        lease.close()
        assertEquals(1, metrics.released.get())
        assertEquals(0, metrics.active.get())
    }

    @Test
    fun `a throwing metrics sink never breaks the lease`() {
        val throwing = object : R2dbcLeaseMetrics {
            override fun acquired() = error("acquired")
            override fun acquisitionFailed() = error("acquisitionFailed")
            override fun heartbeatSucceeded() = error("heartbeatSucceeded")
            override fun heartbeatFailed() = error("heartbeatFailed")
            override fun released() = error("released")
            override fun activeLeases(count: Int) = error("activeLeases")
        }
        val store = store(metrics = throwing, heartbeatIntervalMillis = 50)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "throwing", 600)!!
        Thread.sleep(1_000)
        assertTrue(lease.isValid)
        lease.close()
        assertFalse(store.inspect(0, 0)!!.isHeld)
    }

    @Test
    fun `operationTimeout bounds a database call that never answers`() {
        val hanging = object : ConnectionFactory {
            override fun create(): Publisher<out Connection> = Mono.never()
            override fun getMetadata(): ConnectionFactoryMetadata = connectionFactory.metadata
        }
        val store = store(factory = hanging, operationTimeout = Duration.ofMillis(200))
        val started = System.nanoTime()
        assertThrows<IllegalStateException> { store.tryAcquire(0, 0, "hang", 1_000) }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3_000)
    }

    @Test
    fun `a leased generator fails closed once the lease is lost`() {
        val table = newTable()
        val store = store(table, heartbeatIntervalMillis = 50)
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "generator", 30_000)!!
        val generator = LeasedIdGenerator(SnowflakeIdGenerator(lease.workerId, lease.datacenterId), lease)
        val ids = ConcurrentHashMap.newKeySet<Long>()
        repeat(100) { ids += generator.nextId() }
        assertEquals(100, ids.size)
        sql("UPDATE $table SET owner_token = 'thief:token'")
        eventually { !lease.isValid }
        assertThrows<IllegalStateException> { generator.nextId() }
        lease.close()
    }

    @Test
    fun `a heartbeat interval not shorter than the TTL releases the claimed row`() {
        val store = store(heartbeatIntervalMillis = 1_000)
        store.initialize(1, 0)
        for (ttl in listOf(1_000L, 500L)) {
            val failure = assertThrows<IllegalArgumentException> { store.tryAcquire(0, 0, "slow", ttl) }
            assertEquals("heartbeat interval (1000 ms) must be shorter than the lease TTL ($ttl ms)", failure.message)
            assertFalse(store.inspect(0, 0)!!.isHeld, "the row claimed before the check is released (ttl=$ttl)")
        }
        // The row was released, not just left to expire: a valid TTL claims it at once.
        val lease = checkNotNull(store.tryAcquire(0, 0, "fast-enough", 1_001))
        assertTrue(lease.isValid)
        lease.close()
    }

    @Test
    fun `leases in different datacenters are independent`() {
        val store = store()
        store.initialize(1, 0)
        store.initialize(1, 1)
        val a = store.tryAcquire(0, 0, "dc0", 5_000)!!
        val b = store.tryAcquire(0, 1, "dc1", 5_000)!!
        assertNotEquals(a.datacenterId, b.datacenterId)
        a.close()
        b.close()
    }

    // --- Fencing -------------------------------------------------------------------------------

    private fun validator(table: String = newTable(), factory: ConnectionFactory = connectionFactory) =
        R2dbcFencingTokenValidator(factory, dialect, table).also { it.initialize() }

    private fun executor(table: String = newTable(), factory: ConnectionFactory = connectionFactory) =
        R2dbcFencedOperationExecutor(factory, dialect, table).also { it.initialize() }

    /**
     * Runs a burst through a pool of [maxSize] connections. These tests exercise lock contention,
     * which needs concurrent transactions, not a fresh connection per call: hundreds of unpooled
     * connections in a few seconds can exhaust Oracle XE's dedicated server processes on a CI
     * runner, and the tests that follow then fail to connect.
     */
    private fun <R> withPool(maxSize: Int, block: (ConnectionFactory) -> R): R {
        val pool = ConnectionPool(
            ConnectionPoolConfiguration.builder(connectionFactory)
                .initialSize(0)
                .maxSize(maxSize)
                .maxAcquireTime(Duration.ofSeconds(60))
                .build(),
        )
        try {
            return block(pool)
        } finally {
            pool.dispose()
        }
    }

    /** A side-effect table plus a function that inserts one row into it on the given connection. */
    private fun effects(): Pair<String, (Connection, String) -> Publisher<*>> {
        val table = newTable() + "_fx"
        sql("CREATE TABLE $table (resource_key VARCHAR(200) NOT NULL)")
        return table to { connection, resource ->
            connection.createStatement(dialect.render("INSERT INTO $table (resource_key) VALUES (?)"))
                .bind(0, resource)
                .execute()
        }
    }

    private fun count(sql: String): Long = Mono.usingWhen(
        Mono.from<Connection>(connectionFactory.create()),
        { connection ->
            Flux.from(connection.createStatement(sql).execute())
                .flatMap { result -> Flux.from(result.map { row, _ -> (row.get(0) as Number).toLong() }) }
                .next()
        },
        { connection -> connection.close() },
    ).block(Duration.ofSeconds(10))!!

    @Test
    fun `fencing validator accepts only strictly newer tokens`() {
        val validator = validator()
        validator.initialize()
        assertNull(validator.current("resource"))
        assertTrue(validator.accept("resource", 10))
        assertFalse(validator.accept("resource", 10))
        assertFalse(validator.accept("resource", 9))
        assertEquals(10L, validator.current("resource"))
        assertTrue(validator.accept("resource", 11))
        assertEquals(11L, validator.current("resource"))
        assertTrue(validator.accept("other", 1))
        validator.requireNewer("resource", 12)
        val stale = assertThrows<StaleFencingTokenException> { validator.requireNewer("resource", 12) }
        assertEquals(12L, stale.currentToken)
    }

    @Test
    fun `fencing validator accepts an identical first token only once under contention`() {
        val validator = validator()
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(5) { round ->
                val accepted = pool.invokeAll((1..12).map { Callable { validator.accept("first-$round", 20) } })
                    .count { it.get(30, TimeUnit.SECONDS) }
                assertEquals(1, accepted, "round $round")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `fencing validator keeps the highest token under a concurrent burst`() {
        val validator = validator()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll((1..40L).map { token -> Callable { token to validator.accept("burst", token) } })
                .map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(40L, validator.current("burst"))
            assertTrue(results.single { it.first == 40L }.second)
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Sixteen writers on one existing row: on MySQL a token advance that took a shared lock first
     * (insert-ignore) and upgraded it deadlocked often enough to exhaust the conflict retries.
     */
    @Test
    fun `fencing validator survives a heavy burst on one existing resource`() {
        withPool(16) { factory ->
            val validator = validator(factory = factory)
            assertTrue(validator.accept("hot", 1))
            val pool = Executors.newFixedThreadPool(16)
            try {
                pool.invokeAll((2..256L).map { token -> Callable { validator.accept("hot", token) } })
                    .forEach { it.get(60, TimeUnit.SECONDS) } // rethrows any exhausted conflict
                assertEquals(256L, validator.current("hot"))
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `fencing validator accepts one of many equal tokens on an existing resource`() {
        val validator = validator()
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(5) { round ->
                assertTrue(validator.accept("existing-$round", 1))
                val accepted = pool.invokeAll((1..12).map { Callable { validator.accept("existing-$round", 5) } })
                    .count { it.get(30, TimeUnit.SECONDS) }
                assertEquals(1, accepted, "round $round")
                assertEquals(5L, validator.current("existing-$round"))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `fenced operation runs one of many equal tokens on an existing resource`() {
        val executor = executor()
        val (table, insert) = effects()
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(5) { round ->
                val resource = "existing-$round"
                assertEquals(FencedOperationResult.APPLIED, executor.execute(resource, 1) {})
                val results = pool.invokeAll((1..12).map {
                    Callable {
                        executor.executeWithConnection(resource, 5) { connection -> insert(connection, resource) }
                            .block(Duration.ofSeconds(30))
                    }
                }).map { it.get(60, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it == FencedOperationResult.APPLIED }, "round $round: $results")
                assertEquals(1L, count("SELECT COUNT(*) FROM $table WHERE resource_key = '$resource'"))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `fenced operation keeps the highest token under concurrent advances of one resource`() {
        withPool(16) { factory ->
            val table = newTable()
            val executor = executor(table, factory)
            val (effectsTable, insert) = effects()
            val pool = Executors.newFixedThreadPool(16)
            try {
                val results = pool.invokeAll((1..64L).map { token ->
                    Callable {
                        executor.executeWithConnection("hot", token) { connection -> insert(connection, "hot-$token") }
                            .block(Duration.ofSeconds(60))
                    }
                }).map { it.get(120, TimeUnit.SECONDS) }
                val applied = results.count { it == FencedOperationResult.APPLIED }.toLong()
                assertEquals(64L, R2dbcFencingTokenValidator(connectionFactory, dialect, table).current("hot"))
                assertEquals(applied, count("SELECT COUNT(*) FROM $effectsTable"), "one side effect per applied token")
            } finally {
                pool.shutdownNow()
            }
        }
    }

    // --- MySQL token advance under a race ------------------------------------------------------

    /** Runs [sql] on its own connection, without blocking, and completes when it is done. */
    private fun runElsewhere(sql: String): Mono<Void> = Mono.usingWhen(
        Mono.from<Connection>(connectionFactory.create()),
        { other -> Flux.from(other.createStatement(sql).execute()).flatMap { Mono.from(it.rowsUpdated) }.then() },
        { other -> other.close() },
    )

    /** Wraps [connection] so [hook] runs (and completes) right before each statement executes. */
    private fun beforeStatements(connection: Connection, hook: (String) -> Mono<Void>): Connection =
        java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            val result = try {
                method.invoke(connection, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
            if (method.name != "createStatement") return@newProxyInstance result
            val sql = args!![0] as String
            val statement = result as io.r2dbc.spi.Statement
            java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(io.r2dbc.spi.Statement::class.java)) { _, statementMethod, statementArgs ->
                if (statementMethod.name == "execute") {
                    hook(sql).thenMany(Flux.defer { statement.execute() })
                } else {
                    try {
                        statementMethod.invoke(statement, *(statementArgs ?: emptyArray()))
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.targetException
                    }
                }
            }
        } as Connection

    /**
     * Runs the MySQL token advance for token 10 in a READ COMMITTED transaction, and runs each
     * hook on another connection right before the next statement starting with its prefix (a
     * `null` hook lets that occurrence pass), which forces one exact interleaving. Under MySQL's
     * default REPEATABLE READ the first `UPDATE` holds a gap lock that makes some of these
     * interleavings impossible; READ COMMITTED is a common setting and the one where they happen.
     */
    private fun raceMySqlAdvance(table: String, vararg hooks: Pair<String, String?>): Boolean {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            dialect == R2dbcLeaseDialect.MYSQL || dialect == R2dbcLeaseDialect.MARIADB,
            "the MySQL/MariaDB token advance only",
        )
        val validator = validator(table)
        val pending = java.util.Collections.synchronizedList(hooks.toMutableList())
        val advanced = Mono.usingWhen(
            Mono.from<Connection>(connectionFactory.create()),
            { connection ->
                val raced = beforeStatements(connection) { sql ->
                    val hook = synchronized(pending) {
                        pending.firstOrNull { sql.startsWith(it.first) }?.also { pending.remove(it) }
                    }
                    hook?.second?.let { runElsewhere(it.replace("\$table", table)) } ?: Mono.empty()
                }
                Mono.from(connection.setTransactionIsolationLevel(io.r2dbc.spi.IsolationLevel.READ_COMMITTED))
                    .then(Mono.from(connection.beginTransaction()))
                    .then(validator.advanceMySql(raced, "raced", 10))
                    .flatMap { result -> Mono.from(connection.commitTransaction()).thenReturn(result) }
            },
            { connection -> connection.close() },
        ).block(Duration.ofSeconds(30))!!
        assertTrue(pending.isEmpty(), "every hook must have run: $pending")
        return advanced
    }

    private fun tokenIn(table: String) = R2dbcFencingTokenValidator(connectionFactory, dialect, table).current("raced")

    @Test
    fun `MySQL advance - a lower token created after the empty read is overtaken`() {
        val table = newTable()
        assertTrue(raceMySqlAdvance(table, "INSERT IGNORE" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 5)"))
        assertEquals(10L, tokenIn(table))
    }

    @Test
    fun `MySQL advance - a higher token created after the empty read wins`() {
        val table = newTable()
        assertFalse(raceMySqlAdvance(table, "INSERT IGNORE" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 20)"))
        assertEquals(20L, tokenIn(table))
    }

    @Test
    fun `MySQL advance - a lower token created after the first update is overtaken`() {
        val table = newTable()
        assertTrue(raceMySqlAdvance(table, "SELECT" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 5)"))
        assertEquals(10L, tokenIn(table))
    }

    @Test
    fun `MySQL advance - a token advanced past ours after the read wins`() {
        val table = newTable()
        val advanced = raceMySqlAdvance(
            table,
            "SELECT" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 5)",
            "UPDATE" to null, // the first UPDATE runs undisturbed and finds no row
            "UPDATE" to "UPDATE \$table SET fencing_token = 20 WHERE resource_key = 'raced'",
        )
        assertFalse(advanced)
        assertEquals(20L, tokenIn(table))
    }

    @Test
    fun `fencing validator works without blocking on a non-blocking thread`() {
        val validator = validator()
        fun <T : Any> onParallel(mono: Mono<T>): T? = mono.subscribeOn(Schedulers.parallel()).block(Duration.ofSeconds(10))
        assertEquals(true, onParallel(validator.acceptAsync("async", 5)), "first accept")
        assertEquals(false, onParallel(validator.acceptAsync("async", 5)), "repeated accept")
        assertEquals(5L, onParallel(validator.currentAsync("async")), "current")
        assertNull(onParallel(validator.currentAsync("never-seen")), "unknown resource")
    }

    @Test
    fun `fenced operation applies the side effect only for a newer token`() {
        val executor = executor()
        val (table, insert) = effects()
        val run = { token: Long ->
            executor.executeWithConnection("order", token) { connection -> insert(connection, "order-$token") }
                .block(Duration.ofSeconds(10))
        }
        assertEquals(FencedOperationResult.APPLIED, run(5))
        assertEquals(FencedOperationResult.REJECTED_STALE, run(5))
        assertEquals(FencedOperationResult.REJECTED_STALE, run(4))
        assertEquals(FencedOperationResult.APPLIED, run(6))
        assertEquals(2L, count("SELECT COUNT(*) FROM $table"))
    }

    @Test
    fun `a failing side effect rolls back the token`() {
        val table = newTable()
        val executor = executor(table)
        val (effectsTable, insert) = effects()
        assertThrows<IllegalStateException> {
            executor.executeWithConnection("order", 7) { connection ->
                Flux.from(insert(connection, "order")).then(Mono.error<Unit>(IllegalStateException("side effect failed")))
            }.block(Duration.ofSeconds(10))
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM $effectsTable"))
        assertNull(R2dbcFencingTokenValidator(connectionFactory, dialect, table).current("order"))
        val retried = executor.executeWithConnection("order", 7) { connection -> insert(connection, "order") }
            .block(Duration.ofSeconds(10))
        assertEquals(FencedOperationResult.APPLIED, retried)
    }

    @Test
    fun `a conflict raised by the side effect itself is never retried`() {
        val executor = executor()
        val calls = AtomicInteger()
        assertThrows<R2dbcDataIntegrityViolationException> {
            executor.executeWithConnection("order", 3) {
                calls.incrementAndGet()
                Mono.error<Unit>(R2dbcDataIntegrityViolationException("duplicate", "23505", 0))
            }.block(Duration.ofSeconds(10))
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun `concurrent first creation of a resource runs exactly one side effect`() {
        val executor = executor()
        val (table, insert) = effects()
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(5) { round ->
                val resource = "fresh-$round"
                val results = pool.invokeAll((1..12).map {
                    Callable {
                        executor.executeWithConnection(resource, 1) { connection -> insert(connection, resource) }
                            .block(Duration.ofSeconds(30))
                    }
                }).map { it.get(60, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it == FencedOperationResult.APPLIED }, "round $round: $results")
                assertEquals(1L, count("SELECT COUNT(*) FROM $table WHERE resource_key = '$resource'"))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `the blocking executor runs a side effect only when applied`() {
        val executor = executor()
        val calls = AtomicInteger()
        assertEquals(FencedOperationResult.APPLIED, executor.execute("job", 2) { calls.incrementAndGet() })
        assertEquals(FencedOperationResult.REJECTED_STALE, executor.execute("job", 2) { calls.incrementAndGet() })
        assertEquals(1, calls.get())
    }

    @Test
    fun `fencing tables are shared with the lease token of an acquired lease`() {
        val store = store()
        store.initialize(1, 0)
        val lease = store.tryAcquire(0, 0, "fenced", 30_000)!!
        val executor = executor()
        val (table, insert) = effects()
        val result = executor.executeWithConnection("account-1", lease.fencingToken) { connection ->
            insert(connection, "account-1")
        }.block(Duration.ofSeconds(10))
        assertEquals(FencedOperationResult.APPLIED, result)
        lease.close()
        val next = store.tryAcquire(0, 0, "next", 30_000)!!
        assertTrue(next.fencingToken > lease.fencingToken)
        val stale = executor.executeWithConnection("account-1", lease.fencingToken) { connection ->
            insert(connection, "stale")
        }.block(Duration.ofSeconds(10))
        assertEquals(FencedOperationResult.REJECTED_STALE, stale)
        assertEquals(1L, count("SELECT COUNT(*) FROM $table"))
        next.close()
    }
}
