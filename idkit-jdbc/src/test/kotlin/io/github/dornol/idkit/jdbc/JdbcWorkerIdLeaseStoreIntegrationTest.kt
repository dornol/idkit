package io.github.dornol.idkit.jdbc

import com.microsoft.sqlserver.jdbc.SQLServerDataSource
import com.mysql.cj.jdbc.MysqlDataSource
import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.worker.FencedOperationResult
import io.github.dornol.idkit.worker.LeaseClock
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import oracle.jdbc.pool.OracleDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.mariadb.jdbc.MariaDbDataSource
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

class PostgresJdbcWorkerIdLeaseStoreIntegrationTest : JdbcWorkerIdLeaseStoreContract() {
    override val dialect = JdbcLeaseDialect.POSTGRESQL

    override fun startDatabase(): DataSource {
        val container = start(
            GenericContainer(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_DB", "idkit")
                .withEnv("POSTGRES_USER", "idkit")
                .withEnv("POSTGRES_PASSWORD", "idkit")
                .withExposedPorts(5432)
                // initdb runs a temporary server first, so the readiness line appears twice.
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2)),
        )
        return PGSimpleDataSource().apply {
            setServerNames(arrayOf(container.host))
            portNumbers = intArrayOf(container.getMappedPort(5432))
            databaseName = "idkit"
            user = "idkit"
            password = "idkit"
        }
    }
}

class MySqlJdbcWorkerIdLeaseStoreIntegrationTest : JdbcWorkerIdLeaseStoreContract() {
    override val dialect = JdbcLeaseDialect.MYSQL

    override fun startDatabase(): DataSource {
        val container = start(
            GenericContainer(DockerImageName.parse("mysql:8.4"))
                .withEnv("MYSQL_DATABASE", "idkit")
                .withEnv("MYSQL_USER", "idkit")
                .withEnv("MYSQL_PASSWORD", "idkit")
                .withEnv("MYSQL_ROOT_PASSWORD", "root")
                .withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*port: 3306(\\s.*)?", 1)),
        )
        return MysqlDataSource().apply {
            setURL("jdbc:mysql://${container.host}:${container.getMappedPort(3306)}/idkit")
            user = "idkit"
            password = "idkit"
        }
    }
}

class MariaDbJdbcWorkerIdLeaseStoreIntegrationTest : JdbcWorkerIdLeaseStoreContract() {
    override val dialect = JdbcLeaseDialect.MARIADB

    override fun startDatabase(): DataSource {
        val container = start(
            GenericContainer(DockerImageName.parse("mariadb:11.8"))
                .withEnv("MARIADB_DATABASE", "idkit")
                .withEnv("MARIADB_USER", "idkit")
                .withEnv("MARIADB_PASSWORD", "idkit")
                .withEnv("MARIADB_ROOT_PASSWORD", "root")
                .withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*port: 3306(\\s.*)?", 1)),
        )
        return MariaDbDataSource().apply {
            setUrl("jdbc:mariadb://${container.host}:${container.getMappedPort(3306)}/idkit")
            setUser("idkit")
            setPassword("idkit")
        }
    }
}

class MsSqlJdbcWorkerIdLeaseStoreIntegrationTest : JdbcWorkerIdLeaseStoreContract() {
    override val dialect = JdbcLeaseDialect.MSSQL

    override fun startDatabase(): DataSource {
        val container = start(
            GenericContainer(DockerImageName.parse("mcr.microsoft.com/mssql/server:2022-latest"))
                .withEnv("ACCEPT_EULA", "Y")
                .withEnv("MSSQL_SA_PASSWORD", PASSWORD)
                .withEnv("MSSQL_PID", "Developer")
                .withExposedPorts(1433)
                .waitingFor(Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)),
        )
        return SQLServerDataSource().apply {
            serverName = container.host
            portNumber = container.getMappedPort(1433)
            databaseName = "master"
            setUser("sa")
            setPassword(PASSWORD)
            trustServerCertificate = true
        }
    }

    private companion object {
        const val PASSWORD = "IdkitTest_1234!"
    }
}

class OracleJdbcWorkerIdLeaseStoreIntegrationTest : JdbcWorkerIdLeaseStoreContract() {
    override val dialect = JdbcLeaseDialect.ORACLE

    override fun startDatabase(): DataSource {
        val container = start(
            GenericContainer(DockerImageName.parse("gvenzl/oracle-xe:21-slim-faststart"))
                .withEnv("ORACLE_PASSWORD", PASSWORD)
                .withExposedPorts(1521)
                .waitingFor(Wait.forLogMessage(".*DATABASE IS READY TO USE.*", 1))
                .withStartupTimeout(Duration.ofMinutes(5)),
        )
        return OracleDataSource().apply {
            url = "jdbc:oracle:thin:@${container.host}:${container.getMappedPort(1521)}/XEPDB1"
            setUser("system")
            setPassword(PASSWORD)
        }
    }

    /**
     * Opening an Oracle connection takes hundreds of milliseconds, longer than the heartbeat
     * period of the sub-second TTLs used here, so this suite runs through a pool as applications
     * do. The other databases stay unpooled, the harsher path.
     */
    override fun connect(dataSource: DataSource): DataSource =
        HikariDataSource(HikariConfig().apply { this.dataSource = dataSource; maximumPoolSize = 20 })

    private companion object {
        const val PASSWORD = "IdkitTest_1234!"
    }
}

/**
 * The lease and fencing behavior every supported database must provide; one subclass per dialect,
 * mirroring `idkit-r2dbc`'s contract. Fault injection that relies on PostgreSQL's SQL text lives
 * in [JdbcFencingFaultInjectionIntegrationTest].
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class JdbcWorkerIdLeaseStoreContract {
    protected abstract val dialect: JdbcLeaseDialect

    /** Starts the database (through [start]) and returns a DataSource for it. */
    protected abstract fun startDatabase(): DataSource

    /** Builds the DataSource the tests use; subclasses may put a pool in front of the driver. */
    protected open fun connect(dataSource: DataSource): DataSource = dataSource

    private val containers = mutableListOf<GenericContainer<*>>()
    private lateinit var dataSource: DataSource
    private lateinit var scheduler: ScheduledExecutorService
    private lateinit var store: JdbcWorkerIdLeaseStore

    protected fun start(container: GenericContainer<*>): GenericContainer<*> {
        containers += container
        return container.apply { start() }
    }

    @BeforeAll
    fun startContainer() {
        requireDocker("JDBC integration tests")
        val driver = startDatabase()
        awaitLogins(driver)
        dataSource = connect(driver)
        scheduler = Executors.newScheduledThreadPool(4)
        store = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )
    }

    @AfterAll
    fun stopContainer() {
        if (::scheduler.isInitialized) scheduler.shutdownNow()
        (if (::dataSource.isInitialized) dataSource as? AutoCloseable else null)?.close()
        containers.asReversed().forEach { it.stop() }
    }

    /**
     * A readiness log line does not mean logins work yet (MySQL logs one for its init server,
     * SQL Server rejects `sa` for a moment), so wait until a connection validates.
     */
    private fun awaitLogins(dataSource: DataSource, timeout: Duration = Duration.ofMinutes(2)) {
        val deadline = System.nanoTime() + timeout.toNanos()
        var last: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                dataSource.connection.use { if (it.isValid(5)) return }
            } catch (failure: Exception) {
                last = failure
            }
            Thread.sleep(500)
        }
        throw IllegalStateException("database did not accept logins within $timeout", last)
    }

    @Test
    fun `migrationSql applies to an empty schema and can be re-run`() {
        val migrated = JdbcWorkerIdLeaseStore(dataSource, scheduler, dialect, tableName = "idkit_test_migrated_lease")
        val statements = migrated.migrationSql(3, datacenterId = 4)
        repeat(2) {
            dataSource.connection.use { connection ->
                statements.forEach { sql -> connection.createStatement().use { it.execute(sql) } }
            }
        }
        migrated.validateSchema(3, datacenterId = 4)
        val lease = migrated.acquireAny(3, datacenterId = 4, owner = "migrated", ttlMillis = 2_000, initializeSchema = false)
        assertEquals(1L, lease.fencingToken, "migrated rows start without a token")
        lease.close()
    }

    @Test
    fun `acquire is atomic and conflicting owner is rejected`() {
        val first = store.acquireAny(4, datacenterId = 1, owner = "node-a", ttlMillis = 2_000)
        store.validateSchema(4, datacenterId = 1)
        assertTrue(store.migrationSql(2, datacenterId = 1).size >= 3, "the table plus one row per worker")
        assertEquals(0, first.workerId)
        assertNull(store.tryAcquire(0, 1, "node-b", 2_000))

        first.close()
        assertNotNull(store.tryAcquire(0, 1, "node-b", 2_000)?.also { it.close() })
    }

    @Test
    fun `heartbeat keeps lease alive beyond initial ttl`() {
        store.initialize(4, 2)
        val lease = store.tryAcquire(1, 2, "heartbeat", 900)
        assertNotNull(lease)
        Thread.sleep(1_500)
        assertTrue(lease!!.isValid)
        assertNull(store.tryAcquire(1, 2, "other", 900))
        lease.close()
    }

    @Test
    fun `a heartbeat interval not shorter than the TTL fails and releases the claimed row`() {
        val slowStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_slow_heartbeat_lease",
            heartbeatIntervalMillis = 1_000,
        )
        slowStore.initialize(1, 21)
        for (ttl in listOf(1_000L, 500L)) {
            val failure = assertThrows<IllegalArgumentException> { slowStore.tryAcquire(0, 21, "slow", ttl) }
            assertEquals("heartbeat interval (1000 ms) must be shorter than the lease TTL ($ttl ms)", failure.message)
            assertFalse(slowStore.inspect(0, 21)!!.isHeld, "the row claimed before the check is released (ttl=$ttl)")
        }
        // The row was released, not just left to expire: a valid TTL claims it at once.
        val lease = checkNotNull(slowStore.tryAcquire(0, 21, "fast-enough", 1_001))
        assertTrue(lease.isValid)
        lease.close()
    }

    @Test
    fun `lease becomes invalid locally when its deadline passes before heartbeat runs`() {
        val now = AtomicLong(System.currentTimeMillis())
        val clockedStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_deadline_lease",
            clock = LeaseClock { now.get() },
        )
        clockedStore.initialize(1, 20)
        val lease = clockedStore.tryAcquire(0, 20, "deadline", 1_000)!!
        assertTrue(lease.isValid)

        now.addAndGet(1_001)

        assertFalse(lease.isValid)
        lease.close()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE idkit_test_deadline_lease SET owner_token = NULL, lease_until = NULL WHERE datacenter_id = 20 AND worker_id = 0",
            ).use { it.executeUpdate() }
        }
    }

    @Test
    fun `backward wall clock movement cannot extend a local lease`() {
        val now = AtomicLong(10_000L)
        val clockedStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_clock_rollback_lease",
            clock = LeaseClock { now.get() },
        )
        clockedStore.initialize(1, 21)
        val lease = clockedStore.tryAcquire(0, 21, "clock-rollback", 1_000)!!

        now.set(9_000L)
        assertTrue(lease.isValid)
        now.set(11_001L)
        assertFalse(lease.isValid)
        lease.close()
    }

    @Test
    fun `inspect reports lease ownership and release`() {
        store.initialize(1, 7)
        val empty = store.inspect(0, 7)
        assertNotNull(empty)
        assertFalse(empty!!.isHeld)

        val lease = store.tryAcquire(0, 7, "inspect", 2_000)
        val held = store.inspect(0, 7)
        assertNotNull(held)
        assertTrue(held!!.isHeld)
        assertEquals("inspect", held.owner)
        assertNotNull(held.tokenFingerprint)
        assertTrue(held.remainingTtlMillis > 0)
        assertTrue(held.fencingToken > 0)
        lease!!.close()

        assertFalse(store.inspect(0, 7)!!.isHeld)
    }

    @Test
    fun `heartbeat failure is reported once`() {
        store.initialize(1, 8)
        val failures = CopyOnWriteArrayList<Throwable>()
        val failed = AtomicBoolean(false)
        val failingStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource.withConnectionFailure(failed),
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
            failureListener = JdbcLeaseFailureListener { _, _, cause -> failures += cause },
        )
        val lease = failingStore.tryAcquire(0, 8, "callback", 300)!!
        failed.set(true)
        eventually { failures.size == 1 }
        assertFalse(lease.isValid)
        Thread.sleep(150)
        assertEquals(1, failures.size)
        lease.close()
    }

    @Test
    fun `closing store releases all active leases`() {
        val closableStore = JdbcWorkerIdLeaseStore(dataSource, scheduler, dialect, tableName = "idkit_test_worker_lease")
        closableStore.initialize(1, 9)
        val lease = closableStore.tryAcquire(0, 9, "shutdown", 30_000)
        assertNotNull(lease)
        assertTrue(closableStore.inspect(0, 9)!!.isHeld)

        closableStore.close()
        closableStore.close()

        assertFalse(closableStore.inspect(0, 9)!!.isHeld)
        assertFalse(lease!!.isValid)
        assertThrows<IllegalStateException> {
            closableStore.tryAcquire(0, 9, "after-close", 30_000)
        }
    }

    @Test
    fun `lease can be reacquired after explicit release`() {
        store.initialize(4, 3)
        val lease = store.tryAcquire(2, 3, "short-lived", 300)
        assertNotNull(lease)
        lease!!.close()
        val reacquired = store.tryAcquire(2, 3, "new-owner", 2_000)
        assertNotNull(reacquired)
        reacquired?.close()
    }

    @Test
    fun `acquire retries until an occupied worker is released`() {
        store.initialize(1, 30)
        val occupied = store.tryAcquire(0, 30, "occupied", 5_000)!!
        scheduler.schedule({ occupied.close() }, 100, TimeUnit.MILLISECONDS)

        val acquired = store.acquireAny(
            workerCount = 1,
            datacenterId = 30,
            owner = "retrying",
            ttlMillis = 2_000,
            acquisitionAttempts = 4,
            acquisitionRetryDelayMillis = 150,
        )

        assertEquals("retrying", store.inspect(0, 30)!!.owner)
        acquired.close()
    }

    @Test
    fun `heartbeat tolerates a transient backend outage until the local deadline`() {
        store.initialize(1, 31)
        val failed = AtomicBoolean(false)
        val heartbeatFailures = AtomicInteger()
        val heartbeatSuccesses = AtomicInteger()
        val resilientStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource.withConnectionFailure(failed),
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
            metrics = object : JdbcLeaseMetrics {
                override fun acquired() = Unit
                override fun acquisitionFailed() = Unit
                override fun heartbeatSucceeded() { heartbeatSuccesses.incrementAndGet() }
                override fun heartbeatFailed() { heartbeatFailures.incrementAndGet() }
                override fun released() = Unit
                override fun activeLeases(count: Int) = Unit
            },
        )
        val lease = resilientStore.tryAcquire(0, 31, "resilient", 900)!!
        failed.set(true)

        eventually { heartbeatFailures.get() == 1 }
        assertTrue(lease.isValid)

        failed.set(false)
        eventually { heartbeatSuccesses.get() >= 1 && lease.isValid }
        assertTrue(lease.isValid)
        lease.close()
    }

    @Test
    fun `release backend failure does not escape close and invalidates locally`() {
        store.initialize(1, 32)
        val failed = AtomicBoolean(false)
        val failingStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource.withConnectionFailure(failed),
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )
        val lease = failingStore.tryAcquire(0, 32, "release-failure", 5_000)!!
        failed.set(true)

        assertDoesNotThrow { lease.close() }
        assertFalse(lease.isValid)
    }

    @Test
    fun `scheduler registration failure rolls back the acquired JDBC lease`() {
        store.initialize(1, 33)
        val rejectedScheduler = Executors.newSingleThreadScheduledExecutor()
        rejectedScheduler.shutdownNow()
        val rejectedStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = rejectedScheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )

        assertThrows<RuntimeException> {
            rejectedStore.tryAcquire(0, 33, "scheduler-rejected", 5_000)
        }
        assertFalse(store.inspect(0, 33)!!.isHeld)
    }

    @Test
    fun `recovery reacquires another JDBC worker after the current lease is lost`() {
        val datacenterId = 40
        store.initialize(2, datacenterId)
        val initialLease = store.tryAcquire(0, datacenterId, "recovery-original", 2_000)!!
        val generator = RecoveringLeasedIdGenerator(
            initialLease = initialLease,
            initialGenerator = workerGenerator(initialLease),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 50,
            acquire = {
                store.acquireAny(2, datacenterId, "recovery-replacement", 2_000)
            },
            generatorFactory = ::workerGenerator,
        )

        try {
            assertEquals(0L, generator.nextId())
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "UPDATE idkit_test_worker_lease SET owner_token = 'foreign-owner' WHERE datacenter_id = ? AND worker_id = 0",
                ).use { statement ->
                    statement.setInt(1, datacenterId)
                    statement.executeUpdate()
                }
            }

            eventually { generator.currentLease.workerId == 1 }
            assertEquals(1L, generator.nextId())
        } finally {
            generator.close()
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "UPDATE idkit_test_worker_lease SET owner_token = NULL, lease_until = NULL WHERE datacenter_id = ?",
                ).use { statement ->
                    statement.setInt(1, datacenterId)
                    statement.executeUpdate()
                }
            }
        }
    }

    private fun workerGenerator(lease: WorkerIdLease): IdGenerator<Long> = object : IdGenerator<Long> {
        override fun nextId(): Long = lease.workerId.toLong()
    }

    @Test
    fun `heartbeat failure invalidates lease and generator fails closed`() {
        store.initialize(1, 4)
        val failed = AtomicBoolean(false)
        val failingDataSource = dataSource.withConnectionFailure(failed)
        val failingStore = JdbcWorkerIdLeaseStore(
            dataSource = failingDataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )
        val lease = failingStore.tryAcquire(0, 4, "failure", 300)
        assertNotNull(lease)
        failed.set(true)

        eventually { !lease!!.isValid }
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId() = 1L
        }, lease!!)
        assertThrows<IllegalStateException> { generator.nextId() }
        lease.close()
    }

    @Test
    fun `ownership loss invalidates the lease on the first failed heartbeat`() {
        store.initialize(1, 41)
        val heartbeatFailures = AtomicInteger()
        val thresholdStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
            metrics = object : JdbcLeaseMetrics {
                override fun acquired() = Unit
                override fun acquisitionFailed() = Unit
                override fun heartbeatSucceeded() = Unit
                override fun heartbeatFailed() { heartbeatFailures.incrementAndGet() }
                override fun released() = Unit
                override fun activeLeases(count: Int) = Unit
            },
        )
        val lease = thresholdStore.tryAcquire(0, 41, "threshold", 900)!!
        // Another owner took the row: the heartbeat's owner-token match now updates zero rows.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE idkit_test_worker_lease SET owner_token = 'foreign:token' WHERE datacenter_id = 41 AND worker_id = 0",
            ).use { it.executeUpdate() }
        }

        eventually { !lease.isValid }
        assertEquals(1, heartbeatFailures.get(), "the first definitive loss must invalidate the lease")
        lease.close()
        assertEquals("foreign", store.inspect(0, 41)!!.owner, "an invalidated lease must not release a foreign row")
    }

    @Test
    fun `expired lease can be taken over and stale owner cannot release the new lease`() {
        store.initialize(1, 5)
        val original = store.tryAcquire(0, 5, "original", 30_000)
        assertNotNull(original)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE idkit_test_worker_lease SET lease_until = 0 WHERE datacenter_id = 5 AND worker_id = 0",
            ).use { it.executeUpdate() }
        }

        val replacement = store.tryAcquire(0, 5, "replacement", 30_000)
        assertNotNull(replacement)
        original!!.close()
        assertNull(store.tryAcquire(0, 5, "third-owner", 30_000))
        replacement!!.close()
    }

    @Test
    fun `concurrent acquisition assigns each worker to at most one owner`() {
        val workerCount = 8
        val owners = Executors.newFixedThreadPool(workerCount)
        try {
            store.initialize(workerCount, 6)
            val futures: List<Future<WorkerIdLease?>> = (0 until workerCount * 2).map { index ->
                owners.submit<WorkerIdLease?> {
                    runCatching { store.acquireAny(workerCount, 6, "concurrent-$index", 30_000) }.getOrNull()
                }
            }
            val leases = futures.mapNotNull { it.get(10, TimeUnit.SECONDS) }
            assertEquals(workerCount, leases.size)
            assertEquals(workerCount, leases.map { it.workerId }.toSet().size)
            leases.forEach { it.close() }
        } finally {
            owners.shutdownNow()
        }
    }

    @Test
    fun `custom table name rejects unsafe SQL identifiers`() {
        assertThrows<IllegalArgumentException> {
            JdbcWorkerIdLeaseStore(dataSource, scheduler, dialect, tableName = "worker; DROP TABLE x")
        }
    }

    @Test
    fun `JDBC fencing validator rejects stale tokens atomically`() {
        val validator = JdbcFencingTokenValidator(dataSource, dialect, tableName = "idkit_test_fencing_token")
        validator.initialize()

        assertTrue(validator.accept("orders", 10))
        assertFalse(validator.accept("orders", 9))
        assertTrue(validator.accept("orders", 11))
        assertEquals(11L, validator.current("orders"))
    }

    @Test
    fun `JDBC fencing validator survives a concurrent token stress burst`() {
        val validator = JdbcFencingTokenValidator(dataSource, dialect, tableName = "idkit_test_fencing_stress")
        validator.initialize()
        val workers = Executors.newFixedThreadPool(16)
        try {
            val futures = (1L..256L).map { token ->
                workers.submit(Callable { validator.accept("stress", token) })
            }
            futures.forEach { it.get(20, TimeUnit.SECONDS) }
            assertEquals(256L, validator.current("stress"))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `JDBC fencing validator accepts an identical first token only once under contention`() {
        val validator = JdbcFencingTokenValidator(dataSource, dialect, tableName = "idkit_test_fencing_contention")
        validator.initialize()
        val workers = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..32).map {
                workers.submit(Callable { validator.accept("same-token", 7) })
            }
            val accepted = futures.count { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, accepted)
            assertEquals(7L, validator.current("same-token"))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `JDBC fenced operation rolls back stale side effects`() {
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = "idkit_test_fenced_ops")
        executor.initialize()
        dataSource.connection.use { connection ->
            runCatching { connection.createStatement().use { it.execute("DROP TABLE idkit_test_fenced_value") } }
            connection.createStatement().use { it.execute("CREATE TABLE idkit_test_fenced_value (amount INT NOT NULL)") }
        }

        assertEquals(FencedOperationResult.APPLIED, executor.executeWithConnection("orders", 10) { connection ->
            connection.prepareStatement("INSERT INTO idkit_test_fenced_value (amount) VALUES (?)").use { it.setInt(1, 10); it.executeUpdate() }
        })
        assertEquals(FencedOperationResult.REJECTED_STALE, executor.execute("orders", 9) { error("stale operation ran") })
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM idkit_test_fenced_value").use { result ->
                    result.next(); assertEquals(1, result.getInt(1))
                }
            }
        }
    }

    @Test
    fun `JDBC fenced operation handles concurrent first resource creation`() {
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = "idkit_test_fenced_race")
        executor.initialize()
        val workers = Executors.newFixedThreadPool(8)
        try {
            val futures = (1L..32L).map { token ->
                workers.submit(Callable {
                    executor.execute("race", token) { /* transaction boundary is the assertion */ }
                })
            }
            val results = futures.map { it.get(10, TimeUnit.SECONDS) }
            assertTrue(results.all { it == FencedOperationResult.APPLIED || it == FencedOperationResult.REJECTED_STALE })
            assertEquals(32L, JdbcFencingTokenValidator(dataSource, dialect, tableName = "idkit_test_fenced_race").current("race"))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `JDBC fencing token rolls back when side effect fails`() {
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = "idkit_test_fenced_rollback")
        executor.initialize()
        assertThrows<IllegalStateException> {
            executor.execute("rollback", 10) { throw IllegalStateException("side effect failed") }
        }
        assertEquals(FencedOperationResult.APPLIED, executor.execute("rollback", 10) { })
    }


    @Test
    fun `connections are returned to the pool with auto-commit restored`() {
        val physical = dataSource.connection
        try {
            val pooled = physical.asSingleConnectionPool()
            val leaseStore = JdbcWorkerIdLeaseStore(
                dataSource = pooled,
                scheduler = scheduler,
                dialect = dialect,
                tableName = "idkit_test_worker_lease",
            )
            leaseStore.initialize(1, 42)
            assertTrue(physical.autoCommit, "initialize must restore auto-commit")

            val lease = leaseStore.tryAcquire(0, 42, "autocommit", 5_000)!!
            assertTrue(physical.autoCommit, "successful acquisition must restore auto-commit")
            assertNull(leaseStore.tryAcquire(0, 42, "autocommit-rival", 5_000))
            assertTrue(physical.autoCommit, "rejected acquisition must restore auto-commit")
            lease.close()

            val executor = JdbcFencedOperationExecutor(pooled, dialect, tableName = "idkit_test_fenced_ops")
            executor.initialize()
            assertEquals(FencedOperationResult.APPLIED, executor.execute("autocommit-resource", 1) {})
            assertTrue(physical.autoCommit, "applied fenced operation must restore auto-commit")
            assertEquals(FencedOperationResult.REJECTED_STALE, executor.execute("autocommit-resource", 1) {})
            assertTrue(physical.autoCommit, "rejected fenced operation must restore auto-commit")
            assertThrows<IllegalStateException> { executor.execute("autocommit-resource", 2) { error("boom") } }
            assertTrue(physical.autoCommit, "failed fenced operation must restore auto-commit")
        } finally {
            physical.close()
        }
    }

    @Test
    fun `acquireAny can skip DDL and runs it only once by default`() {
        store.initialize(2, 43)
        val ddlStatements = AtomicInteger()
        val ddlCounting = dataSource.countingCreateStatement(ddlStatements)
        val noDdlStore = JdbcWorkerIdLeaseStore(
            dataSource = ddlCounting,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )

        val withoutDdl = noDdlStore.acquireAny(2, 43, "no-ddl", 5_000, initializeSchema = false)
        assertEquals(0, ddlStatements.get(), "initializeSchema=false must not run DDL")
        withoutDdl.close()

        val first = noDdlStore.acquireAny(2, 43, "ddl-once", 5_000)
        val afterFirst = ddlStatements.get()
        assertTrue(afterFirst > 0, "default acquireAny still initializes the schema")
        val second = noDdlStore.acquireAny(2, 43, "ddl-once", 5_000)
        assertEquals(afterFirst, ddlStatements.get(), "DDL must not rerun for the same slot range")
        first.close()
        second.close()
    }

    @Test
    fun `acquireAny re-creates worker rows removed at runtime without rerunning DDL`() {
        val ddlStatements = AtomicInteger()
        val healingStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource.countingCreateStatement(ddlStatements),
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )
        healingStore.acquireAny(2, 47, "healing", 5_000).close()
        val ddlAfterFirst = ddlStatements.get()

        // An operator truncates the slot rows while the application keeps running.
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM idkit_test_worker_lease WHERE datacenter_id = 47")
                .use { it.executeUpdate() }
        }
        assertNull(store.inspect(0, 47), "precondition: the rows are gone")

        val reacquired = healingStore.acquireAny(2, 47, "healing", 5_000)
        assertEquals(0, reacquired.workerId, "the missing rows must be re-inserted and claimable")
        assertNotNull(store.inspect(1, 47), "every slot in the range is restored")
        assertEquals(ddlAfterFirst, ddlStatements.get(), "healing rows is DML only; DDL still runs once")
        reacquired.close()
    }

    @Test
    fun `recovery succeeds after the worker rows were removed while the lease was held`() {
        val healingStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = dialect,
            tableName = "idkit_test_worker_lease",
        )
        val initial = healingStore.acquireAny(2, 48, "recovery-healing", 900)
        val generator = RecoveringLeasedIdGenerator(
            initialLease = initial,
            initialGenerator = workerGenerator(initial),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 50,
            acquire = { healingStore.acquireAny(2, 48, "recovery-healing", 900) },
            generatorFactory = ::workerGenerator,
        )
        try {
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM idkit_test_worker_lease WHERE datacenter_id = 48")
                    .use { it.executeUpdate() }
            }
            // The heartbeat now updates zero rows → the lease is lost → recovery must reacquire.
            eventually { generator.currentLease !== initial && generator.currentLease.isValid }
            assertTrue(generator.nextId() >= 0)
        } finally {
            generator.close()
        }
    }

    // --- throwing metrics must not affect the heartbeat ----------------------------------------

    /** Metrics sink whose selected callbacks throw; counts heartbeat outcomes before throwing. */
    private class ThrowingJdbcMetrics(
        private val throwOnAcquire: Boolean,
        private val throwOnHeartbeat: Boolean,
    ) : JdbcLeaseMetrics {
        val heartbeatFailures = AtomicInteger()
        val heartbeatSuccesses = AtomicInteger()
        override fun acquired() { if (throwOnAcquire) error("metrics down: acquired") }
        override fun acquisitionFailed() { if (throwOnAcquire) error("metrics down: acquisitionFailed") }
        override fun heartbeatSucceeded() {
            heartbeatSuccesses.incrementAndGet()
            if (throwOnHeartbeat) error("metrics down: heartbeatSucceeded")
        }
        override fun heartbeatFailed() {
            heartbeatFailures.incrementAndGet()
            if (throwOnHeartbeat) error("metrics down: heartbeatFailed")
        }
        override fun released() { if (throwOnAcquire) error("metrics down: released") }
        override fun activeLeases(count: Int) { if (throwOnAcquire) error("metrics down: activeLeases") }
    }

    private fun metricsStore(
        metrics: JdbcLeaseMetrics,
        source: DataSource = dataSource,
        failureListener: JdbcLeaseFailureListener = JdbcLeaseFailureListener { _, _, _ -> },
    ) = JdbcWorkerIdLeaseStore(
        dataSource = source,
        scheduler = scheduler,
        dialect = dialect,
        tableName = "idkit_test_worker_lease",
        metrics = metrics,
        failureListener = failureListener,
    )

    @Test
    fun `JDBC lease is acquired and keeps renewing when every metrics callback throws`() {
        store.initialize(1, 44)
        val metrics = ThrowingJdbcMetrics(throwOnAcquire = true, throwOnHeartbeat = true)
        val throwingStore = metricsStore(metrics)

        val lease = throwingStore.tryAcquire(0, 44, "metrics-all", 600)
        assertNotNull(lease, "a throwing metrics sink must not make acquisition fail")

        Thread.sleep(1_500) // well past two TTLs: only an uninterrupted heartbeat keeps it alive
        assertTrue(metrics.heartbeatSuccesses.get() >= 3, "heartbeat must keep running: ${metrics.heartbeatSuccesses}")
        assertTrue(lease!!.isValid)
        assertNull(throwingStore.tryAcquire(0, 44, "rival", 600))

        assertDoesNotThrow { lease.close() }
        assertFalse(store.inspect(0, 44)!!.isHeld, "close must still release the row")
    }

    @Test
    fun `JDBC transient outage with a throwing failure metric does not stop the heartbeat`() {
        store.initialize(1, 45)
        val failed = AtomicBoolean(false)
        val metrics = ThrowingJdbcMetrics(throwOnAcquire = false, throwOnHeartbeat = true)
        val flakyStore = metricsStore(metrics, source = dataSource.withConnectionFailure(failed))

        val lease = flakyStore.tryAcquire(0, 45, "metrics-transient", 900)!!
        failed.set(true)
        eventually { metrics.heartbeatFailures.get() >= 1 }
        failed.set(false)

        // Before the fix the first throwing heartbeatFailed() cancelled the periodic task and the
        // lease lapsed at its local deadline (900 ms). It must now renew again.
        val successesAfterOutage = metrics.heartbeatSuccesses.get()
        Thread.sleep(1_500)
        assertTrue(metrics.heartbeatSuccesses.get() > successesAfterOutage, "heartbeat must resume")
        assertTrue(lease.isValid, "lease must survive a transient outage shorter than its TTL")
        lease.close()
    }

    @Test
    fun `JDBC ownership loss is detected by the heartbeat even when metrics throw`() {
        store.initialize(1, 46)
        val causes = CopyOnWriteArrayList<Throwable>()
        val metrics = ThrowingJdbcMetrics(throwOnAcquire = false, throwOnHeartbeat = true)
        val lossStore = metricsStore(metrics, failureListener = JdbcLeaseFailureListener { _, _, cause -> causes += cause })

        // TTL 3 s, heartbeat every 1 s: the heartbeat must notice the loss long before the local
        // deadline would invalidate the lease on its own.
        val lease = lossStore.tryAcquire(0, 46, "metrics-loss", 3_000)!!
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE idkit_test_worker_lease SET owner_token = 'foreign:token' WHERE datacenter_id = 46 AND worker_id = 0",
            ).use { it.executeUpdate() }
        }

        eventually(timeoutMillis = 2_500) { causes.isNotEmpty() }
        assertEquals(1, causes.size)
        assertTrue(
            causes.single().message!!.contains("was lost"),
            "must be invalidated by the heartbeat, not by the local deadline: ${causes.single().message}",
        )
        assertFalse(lease.isValid)
        lease.close()
        assertEquals("foreign", store.inspect(0, 46)!!.owner)
    }
    /**
     * Callers compiled against idkit before `initializeSchema` existed still link to the old
     * six-argument `acquireAny`. It is hidden from Kotlin, so call it the way such bytecode does.
     */
    @Test
    fun `the binary-compatible acquireAny overload keeps initializing the schema`() {
        val legacy = JdbcWorkerIdLeaseStore(dataSource, scheduler, dialect, tableName = "idkit_test_legacy_overload")
        val overload = JdbcWorkerIdLeaseStore::class.java.getMethod(
            "acquireAny",
            Int::class.java, Int::class.java, String::class.java, Long::class.java, Int::class.java, Long::class.java,
        )
        assertTrue(overload.isSynthetic, "the overload must stay hidden from Kotlin source")

        val lease = overload.invoke(legacy, 2, 53, "legacy-caller", 5_000L, 1, 0L) as WorkerIdLease

        assertEquals(0, lease.workerId)
        assertTrue(lease.isValid)
        legacy.validateSchema(2, 53) // the table and both rows were created: initializeSchema = true
        assertEquals("legacy-caller", legacy.inspect(0, 53)!!.owner)
        lease.close()
    }

    @Test
    fun `validateSchema fails on missing worker rows or a missing table`() {
        val missingTable = JdbcWorkerIdLeaseStore(dataSource, scheduler, dialect, tableName = "idkit_test_never_created")
        assertThrows<SQLException> { missingTable.validateSchema(1) }

        store.initialize(2, 52)
        store.validateSchema(2, 52)
        val ex = assertThrows<IllegalStateException> { store.validateSchema(3, 52) }
        assertEquals("Expected 3 worker rows for datacenterId=52, found 2", ex.message)
    }

    // --- fencing on an existing resource -------------------------------------------------------

    @Test
    fun `JDBC fencing validator advances an existing token and rejects equal or older ones`() {
        val validator = JdbcFencingTokenValidator(dataSource, dialect, tableName = "idkit_test_fencing_advance")
        validator.initialize()
        assertNull(validator.current("advance"))
        assertTrue(validator.accept("advance", 1))
        for (token in 2L..5L) assertTrue(validator.accept("advance", token), "token $token must advance")
        assertFalse(validator.accept("advance", 5), "an equal token is stale")
        assertFalse(validator.accept("advance", 3), "an older token is stale")
        assertTrue(validator.accept("advance", 100), "tokens may skip ahead")
        assertEquals(100L, validator.current("advance"))
    }

    @Test
    fun `JDBC fencing validator accepts one of many equal tokens on an existing resource`() {
        val validator = JdbcFencingTokenValidator(dataSource, dialect, tableName = "idkit_test_fencing_existing_race")
        validator.initialize()
        val workers = Executors.newFixedThreadPool(8)
        try {
            repeat(10) { round ->
                val resource = "existing-$round"
                assertTrue(validator.accept(resource, 1))
                val start = CountDownLatch(1)
                val futures = (1..16).map {
                    workers.submit(Callable { start.await(); validator.accept(resource, 5) })
                }
                start.countDown()
                assertEquals(1, futures.count { it.get(20, TimeUnit.SECONDS) }, "round $round")
                assertEquals(5L, validator.current(resource))
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `JDBC fenced operation advances an existing resource and rejects equal or older tokens`() {
        val table = "idkit_test_fenced_advance"
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = table)
        executor.initialize()
        val runs = CopyOnWriteArrayList<Long>()
        for (token in listOf(1L, 2L, 7L)) {
            assertEquals(FencedOperationResult.APPLIED, executor.execute("advance", token) { runs += token })
        }
        assertEquals(FencedOperationResult.REJECTED_STALE, executor.execute("advance", 7) { runs += -7L })
        assertEquals(FencedOperationResult.REJECTED_STALE, executor.execute("advance", 6) { runs += -6L })
        assertEquals(listOf(1L, 2L, 7L), runs.toList(), "stale operations must not run")
        assertEquals(7L, JdbcFencingTokenValidator(dataSource, dialect, tableName = table).current("advance"))
    }

    @Test
    fun `JDBC fenced operation runs one of many equal tokens on an existing resource`() {
        val table = "idkit_test_fenced_existing_race"
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = table)
        executor.initialize()
        val workers = Executors.newFixedThreadPool(8)
        try {
            repeat(10) { round ->
                val resource = "existing-$round"
                assertEquals(FencedOperationResult.APPLIED, executor.execute(resource, 1) {})
                val sideEffects = AtomicInteger()
                val start = CountDownLatch(1)
                val futures = (1..16).map {
                    workers.submit(Callable {
                        start.await()
                        executor.executeWithConnection(resource, 5) { sideEffects.incrementAndGet() }
                    })
                }
                start.countDown()
                val results = futures.map { it.get(30, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it == FencedOperationResult.APPLIED }, "round $round: $results")
                assertEquals(1, sideEffects.get(), "round $round: the side effect must run exactly once")
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `JDBC fenced operation keeps the highest token under concurrent advances of one resource`() {
        val table = "idkit_test_fenced_hot"
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = table)
        executor.initialize()
        assertEquals(FencedOperationResult.APPLIED, executor.execute("hot", 1) {})
        val sideEffects = AtomicInteger()
        val workers = Executors.newFixedThreadPool(16)
        try {
            val results = (2L..128L).map { token ->
                workers.submit(Callable { executor.execute("hot", token) { sideEffects.incrementAndGet() } })
            }.map { it.get(60, TimeUnit.SECONDS) } // rethrows any exhausted conflict
            assertEquals(results.count { it == FencedOperationResult.APPLIED }, sideEffects.get(), "one side effect per applied token")
            assertEquals(128L, JdbcFencingTokenValidator(dataSource, dialect, tableName = table).current("hot"))
        } finally {
            workers.shutdownNow()
        }
    }

    /**
     * Many callers racing to create the same, previously unseen resource with the same token:
     * exactly one side effect runs, every other caller observes REJECTED_STALE, and no caller sees
     * a raw unique-constraint error (MERGE/upsert races on SQL Server and Oracle).
     */
    @Test
    fun `JDBC fenced operation runs one of many equal tokens on a new resource`() {
        val executor = JdbcFencedOperationExecutor(dataSource, dialect, tableName = "idkit_test_fenced_new_race")
        executor.initialize()
        val workers = Executors.newFixedThreadPool(16)
        try {
            repeat(20) { round ->
                val resource = "fenced-contention-$round"
                val sideEffects = AtomicInteger()
                val start = CountDownLatch(1)
                val futures = (1..16).map {
                    workers.submit(Callable {
                        start.await()
                        executor.executeWithConnection(resource, 20) { sideEffects.incrementAndGet() }
                    })
                }
                start.countDown()
                val results = futures.map { it.get(30, TimeUnit.SECONDS) } // rethrows any SQL error
                assertEquals(1, results.count { it == FencedOperationResult.APPLIED }, "round $round: $results")
                assertEquals(15, results.count { it == FencedOperationResult.REJECTED_STALE }, "round $round")
                assertEquals(1, sideEffects.get(), "round $round: the side effect must run exactly once")
            }
        } finally {
            workers.shutdownNow()
        }
    }

    // --- MySQL token advance under a race ------------------------------------------------------

    /**
     * Runs [advanceMySqlToken] for token 10 on a READ COMMITTED connection, and runs each hook on
     * another connection right before the next statement starting with its prefix executes (a
     * `null` hook lets that occurrence pass), which forces one exact
     * interleaving. Under MySQL's default REPEATABLE READ the first `UPDATE` holds a gap lock that
     * makes some of these interleavings impossible; READ COMMITTED is a common setting and the
     * one where they happen.
     */
    private fun raceMySqlAdvance(table: String, vararg hooks: Pair<String, String?>): Boolean {
        assumeTrue(dialect === JdbcLeaseDialect.MYSQL, "the MySQL/MariaDB token advance only")
        JdbcFencingTokenValidator(dataSource, dialect, tableName = table).initialize()
        val pending = hooks.toMutableList()
        val raced = dataSource.beforeStatements { sql ->
            val hook = pending.firstOrNull { sql.startsWith(it.first) } ?: return@beforeStatements
            pending.remove(hook)
            val interleaved = hook.second ?: return@beforeStatements // let this occurrence pass
            dataSource.connection.use { other -> other.createStatement().use { it.executeUpdate(interleaved.replace("\$table", table)) } }
        }
        return raced.connection.use { connection ->
            connection.transactionIsolation = java.sql.Connection.TRANSACTION_READ_COMMITTED
            connection.autoCommit = false
            val advanced = advanceMySqlToken(connection, table, "raced", 10)
            connection.commit()
            assertTrue(pending.isEmpty(), "every hook must have run: $pending")
            advanced
        }
    }

    private fun tokenIn(table: String) = JdbcFencingTokenValidator(dataSource, dialect, tableName = table).current("raced")

    @Test
    fun `MySQL advance - a lower token created after the empty read is overtaken`() {
        val table = "idkit_test_race_insert_lower"
        assertTrue(raceMySqlAdvance(table, "INSERT IGNORE" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 5)"))
        assertEquals(10L, tokenIn(table))
    }

    @Test
    fun `MySQL advance - a higher token created after the empty read wins`() {
        val table = "idkit_test_race_insert_higher"
        assertFalse(raceMySqlAdvance(table, "INSERT IGNORE" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 20)"))
        assertEquals(20L, tokenIn(table))
    }

    @Test
    fun `MySQL advance - a lower token created after the first update is overtaken`() {
        val table = "idkit_test_race_read_lower"
        assertTrue(raceMySqlAdvance(table, "SELECT" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 5)"))
        assertEquals(10L, tokenIn(table))
    }

    @Test
    fun `MySQL advance - a token advanced past ours after the read wins`() {
        val table = "idkit_test_race_read_overtaken"
        val advanced = raceMySqlAdvance(
            table,
            "SELECT" to "INSERT INTO \$table (resource_key, fencing_token) VALUES ('raced', 5)",
            "UPDATE" to null, // the first UPDATE runs undisturbed and finds no row
            "UPDATE" to "UPDATE \$table SET fencing_token = 20 WHERE resource_key = 'raced'",
        )
        assertFalse(advanced)
        assertEquals(20L, tokenIn(table))
    }

    // --- acquisition against a failing backend -------------------------------------------------

    private class CountingJdbcMetrics : JdbcLeaseMetrics {
        val acquired = AtomicInteger()
        val acquisitionFailed = AtomicInteger()
        override fun acquired() { acquired.incrementAndGet() }
        override fun acquisitionFailed() { acquisitionFailed.incrementAndGet() }
        override fun heartbeatSucceeded() = Unit
        override fun heartbeatFailed() = Unit
        override fun released() = Unit
        override fun activeLeases(count: Int) = Unit
    }

    @Test
    fun `a backend failure during acquisition is counted and surfaced`() {
        store.initialize(1, 50)
        val metrics = CountingJdbcMetrics()
        val failingStore = JdbcWorkerIdLeaseStore(
            dataSource.withConnectionFailure(AtomicBoolean(true)), scheduler, dialect,
            tableName = "idkit_test_worker_lease", metrics = metrics,
        )

        assertThrows<SQLException> { failingStore.tryAcquire(0, 50, "outage", 5_000) }

        assertEquals(1, metrics.acquisitionFailed.get())
        assertEquals(0, metrics.acquired.get())
        assertFalse(store.inspect(0, 50)!!.isHeld)
    }

    @Test
    fun `acquireAny retries through a transient backend outage`() {
        store.initialize(1, 49)
        val failing = AtomicBoolean(true)
        val metrics = CountingJdbcMetrics()
        val flakyStore = JdbcWorkerIdLeaseStore(
            dataSource.withConnectionFailure(failing), scheduler, dialect,
            tableName = "idkit_test_worker_lease", metrics = metrics,
        )
        scheduler.schedule({ failing.set(false) }, 300, TimeUnit.MILLISECONDS)

        val lease = flakyStore.acquireAny(
            workerCount = 1,
            datacenterId = 49,
            owner = "outage-survivor",
            ttlMillis = 5_000,
            acquisitionAttempts = 20,
            acquisitionRetryDelayMillis = 100,
            initializeSchema = false,
        )

        assertTrue(metrics.acquisitionFailed.get() >= 1, "the outage must have been hit")
        assertEquals(1, metrics.acquired.get())
        assertEquals("outage-survivor", store.inspect(0, 49)!!.owner)
        lease.close()
    }

    @Test
    fun `acquireAny reports the last backend failure once every attempt failed`() {
        val failingStore = JdbcWorkerIdLeaseStore(
            dataSource.withConnectionFailure(AtomicBoolean(true)), scheduler, dialect,
            tableName = "idkit_test_worker_lease",
        )

        val ex = assertThrows<IllegalStateException> {
            failingStore.acquireAny(1, 51, "doomed", 5_000, acquisitionAttempts = 3, initializeSchema = false)
        }

        assertTrue(ex.cause is SQLException, "the last backend failure is the cause: ${ex.cause}")
    }
}
