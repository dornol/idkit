package io.github.dornol.idkit.jdbc

import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.LeaseClock
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.worker.FencedOperationResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.sql.SQLException
import javax.sql.DataSource
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcWorkerIdLeaseStoreIntegrationTest {
    private lateinit var postgres: GenericContainer<*>
    private lateinit var dataSource: PGSimpleDataSource
    private lateinit var scheduler: java.util.concurrent.ScheduledExecutorService
    private lateinit var store: JdbcWorkerIdLeaseStore

    @BeforeAll
    fun startDatabase() {
        requireDocker("Docker is unavailable; skipping JDBC integration tests")
        postgres = GenericContainer(DockerImageName.parse("postgres:16-alpine"))
            .withEnv("POSTGRES_DB", "idkit")
            .withEnv("POSTGRES_USER", "idkit")
            .withEnv("POSTGRES_PASSWORD", "idkit")
            .withExposedPorts(5432)
            // The image starts a temporary server for initdb first, so the readiness line is
            // logged twice; only the second one means the real server accepts connections.
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
        postgres.start()

        dataSource = PGSimpleDataSource().apply {
            setServerNames(arrayOf(postgres.host))
            portNumbers = intArrayOf(postgres.getMappedPort(5432))
            databaseName = "idkit"
            user = "idkit"
            password = "idkit"
        }
        scheduler = Executors.newScheduledThreadPool(2)
        store = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = JdbcLeaseDialect.POSTGRESQL,
            tableName = "idkit_test_worker_lease",
        )
    }

    @AfterAll
    fun stopDatabase() {
        if (::scheduler.isInitialized) scheduler.shutdownNow()
        if (::postgres.isInitialized) postgres.stop()
    }

    @Test
    fun `migrationSql applies to an empty schema and can be re-run`() {
        val migrated = JdbcWorkerIdLeaseStore(dataSource, scheduler, tableName = "idkit_test_migrated_lease")
        val statements = migrated.migrationSql(3, datacenterId = 4)
        repeat(2) {
            dataSource.connection.use { connection ->
                statements.forEach { sql -> connection.createStatement().use { it.execute(sql) } }
            }
        }
        migrated.validateSchema(3, datacenterId = 4)
        migrated.tryAcquire(2, 4, "migrated", 2_000)!!.close()
    }

    @Test
    fun `acquire is atomic and conflicting owner is rejected`() {
        val first = store.acquireAny(4, datacenterId = 1, owner = "node-a", ttlMillis = 2_000)
        store.validateSchema(4, datacenterId = 1)
        assertTrue(store.migrationSql(2, datacenterId = 1).size >= 4)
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
    fun `lease becomes invalid locally when its deadline passes before heartbeat runs`() {
        val now = AtomicLong(System.currentTimeMillis())
        val clockedStore = JdbcWorkerIdLeaseStore(
            dataSource = dataSource,
            scheduler = scheduler,
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
        val closableStore = JdbcWorkerIdLeaseStore(dataSource, scheduler, tableName = "idkit_test_worker_lease")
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            JdbcWorkerIdLeaseStore(dataSource, scheduler, tableName = "worker; DROP TABLE x")
        }
    }

    @Test
    fun `JDBC fencing validator rejects stale tokens atomically`() {
        val validator = JdbcFencingTokenValidator(dataSource, tableName = "idkit_test_fencing_token")
        validator.initialize()

        assertTrue(validator.accept("orders", 10))
        assertFalse(validator.accept("orders", 9))
        assertTrue(validator.accept("orders", 11))
        assertEquals(11L, validator.current("orders"))
    }

    @Test
    fun `JDBC fencing validator survives a concurrent token stress burst`() {
        val validator = JdbcFencingTokenValidator(dataSource, tableName = "idkit_test_fencing_stress")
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
        val validator = JdbcFencingTokenValidator(dataSource, tableName = "idkit_test_fencing_contention")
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
        val executor = JdbcFencedOperationExecutor(dataSource, tableName = "idkit_test_fenced_ops")
        executor.initialize()
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS idkit_test_fenced_value (value INT NOT NULL)") }
            connection.createStatement().use { it.execute("DELETE FROM idkit_test_fenced_value") }
        }

        assertEquals(FencedOperationResult.APPLIED, executor.executeWithConnection("orders", 10) { connection ->
            connection.prepareStatement("INSERT INTO idkit_test_fenced_value (value) VALUES (?)").use { it.setInt(1, 10); it.executeUpdate() }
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
        val executor = JdbcFencedOperationExecutor(dataSource, tableName = "idkit_test_fenced_race")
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
            assertEquals(32L, JdbcFencingTokenValidator(dataSource, tableName = "idkit_test_fenced_race").current("race"))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `JDBC fencing token rolls back when side effect fails`() {
        val executor = JdbcFencedOperationExecutor(dataSource, tableName = "idkit_test_fenced_rollback")
        executor.initialize()
        assertThrows<IllegalStateException> {
            executor.execute("rollback", 10) { throw IllegalStateException("side effect failed") }
        }
        assertEquals(FencedOperationResult.APPLIED, executor.execute("rollback", 10) { })
    }

    private fun eventually(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue(condition())
    }

    private fun requireDocker(message: String) {
        val available = runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
        if (!available && System.getProperty("idkit.requireIntegrationTests").toBoolean()) {
            error(message.removePrefix("Docker is unavailable; skipping ").removeSuffix(" tests"))
        }
        assumeTrue(available, message)
    }

    @Test
    fun `connections are returned to the pool with auto-commit restored`() {
        val physical = dataSource.connection
        try {
            val pooled = physical.asSingleConnectionPool()
            val leaseStore = JdbcWorkerIdLeaseStore(
                dataSource = pooled,
                scheduler = scheduler,
                dialect = JdbcLeaseDialect.POSTGRESQL,
                tableName = "idkit_test_worker_lease",
            )
            leaseStore.initialize(1, 42)
            assertTrue(physical.autoCommit, "initialize must restore auto-commit")

            val lease = leaseStore.tryAcquire(0, 42, "autocommit", 5_000)!!
            assertTrue(physical.autoCommit, "successful acquisition must restore auto-commit")
            assertNull(leaseStore.tryAcquire(0, 42, "autocommit-rival", 5_000))
            assertTrue(physical.autoCommit, "rejected acquisition must restore auto-commit")
            lease.close()

            val executor = JdbcFencedOperationExecutor(pooled, tableName = "idkit_test_fenced_ops")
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
            dialect = JdbcLeaseDialect.POSTGRESQL,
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
        dialect = JdbcLeaseDialect.POSTGRESQL,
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

    // --- fenced operation conflict retry -------------------------------------------------------

    private fun freshExecutor(source: DataSource, table: String): JdbcFencedOperationExecutor {
        JdbcFencedOperationExecutor(dataSource, tableName = table).initialize()
        dataSource.connection.use { c -> c.createStatement().use { it.execute("DELETE FROM $table") } }
        return JdbcFencedOperationExecutor(source, tableName = table)
    }

    private fun storedToken(table: String, resource: String): Long? =
        JdbcFencingTokenValidator(dataSource, tableName = table).current(resource)

    @Test
    fun `fenced operation retries a lost token-advance race and then applies once`() {
        val table = "idkit_test_fenced_retry"
        val upserts = AtomicInteger()
        val executor = freshExecutor(
            dataSource.failingStatements("INSERT INTO $table", upserts, failFirst = 2, sqlState = "23505"),
            table,
        )
        val sideEffects = AtomicInteger()

        val result = executor.execute("retry-resource", 7) { sideEffects.incrementAndGet() }

        assertEquals(FencedOperationResult.APPLIED, result)
        assertEquals(3, upserts.get(), "two simulated conflicts, then the real upsert")
        assertEquals(1, sideEffects.get(), "the side effect runs once, only on the winning attempt")
        assertEquals(7L, storedToken(table, "retry-resource"))
    }

    @Test
    fun `fenced operation gives up after the maximum number of conflict attempts`() {
        val table = "idkit_test_fenced_retry_max"
        val upserts = AtomicInteger()
        val executor = freshExecutor(
            dataSource.failingStatements("INSERT INTO $table", upserts, failFirst = Int.MAX_VALUE, sqlState = "40001"),
            table,
        )
        val sideEffects = AtomicInteger()

        val ex = assertThrows<SQLException> { executor.execute("max-resource", 7) { sideEffects.incrementAndGet() } }

        assertEquals("40001", ex.sqlState, "the last conflict is surfaced unchanged")
        assertEquals(8, upserts.get(), "eight attempts in total")
        assertEquals(0, sideEffects.get())
        assertNull(storedToken(table, "max-resource"))
    }

    @Test
    fun `fenced operation does not retry non-conflict SQL errors`() {
        val table = "idkit_test_fenced_retry_other"
        val upserts = AtomicInteger()
        val executor = freshExecutor(
            dataSource.failingStatements("INSERT INTO $table", upserts, failFirst = Int.MAX_VALUE, sqlState = "42501"),
            table,
        )

        val ex = assertThrows<SQLException> { executor.execute("other-resource", 7) { error("must not run") } }

        assertEquals("42501", ex.sqlState)
        assertEquals(1, upserts.get(), "a permission error is not a race; no retry")
    }

    @Test
    fun `fenced operation does not retry deterministic constraint violations`() {
        // CHECK / NOT NULL share SQLState class 23 with unique violations but never succeed on retry.
        for ((index, failure) in listOf("23514" to 0, "23502" to 0, "23000" to 1048).withIndex()) {
            val table = "idkit_test_fenced_retry_det_$index"
            val upserts = AtomicInteger()
            val executor = freshExecutor(
                dataSource.failingStatements("INSERT INTO $table", upserts, Int.MAX_VALUE, failure.first, failure.second),
                table,
            )
            val ex = assertThrows<SQLException> { executor.execute("det-resource", 7) { error("must not run") } }
            assertEquals(failure.first, ex.sqlState)
            assertEquals(1, upserts.get(), "${failure.first}/${failure.second} must fail on the first attempt")
        }
    }

    @Test
    fun `fenced operation retries vendor duplicate-key codes reported as 23000`() {
        for ((index, vendorCode) in listOf(1, 1062, 2601, 2627).withIndex()) {
            val table = "idkit_test_fenced_retry_vendor_$index"
            val upserts = AtomicInteger()
            val executor = freshExecutor(
                dataSource.failingStatements("INSERT INTO $table", upserts, failFirst = 1, sqlState = "23000", vendorCode = vendorCode),
                table,
            )
            assertEquals(FencedOperationResult.APPLIED, executor.execute("vendor-resource", 7) {})
            assertEquals(2, upserts.get(), "vendor code $vendorCode must be retried once")
        }
    }

    @Test
    fun `a conflict raised by the operation itself is never retried`() {
        val table = "idkit_test_fenced_retry_op"
        val executor = freshExecutor(dataSource, table)
        val sideEffects = AtomicInteger()

        // e.g. the caller's own INSERT hit a duplicate key: SQLState 23505, but after the token
        // advance — re-running would execute the side effect a second time.
        val ex = assertThrows<SQLException> {
            executor.execute("op-resource", 7) {
                sideEffects.incrementAndGet()
                throw SQLException("duplicate key in caller table", "23505")
            }
        }

        assertEquals("23505", ex.sqlState)
        assertEquals(1, sideEffects.get(), "the operation must run exactly once")
        assertNull(storedToken(table, "op-resource"), "the token advance is rolled back with it")
    }

    @Test
    fun `a conflict at commit time is never retried`() {
        val table = "idkit_test_fenced_retry_commit"
        val commits = AtomicInteger()
        val executor = freshExecutor(dataSource.failingCommits(commits, sqlState = "40001"), table)
        val sideEffects = AtomicInteger()

        assertThrows<SQLException> { executor.execute("commit-resource", 7) { sideEffects.incrementAndGet() } }

        assertEquals(1, commits.get(), "commit is attempted once")
        assertEquals(1, sideEffects.get(), "a failed commit must not re-run the side effect")
        assertNull(storedToken(table, "commit-resource"))
    }

    @Test
    fun `fencing validator also stops after the maximum number of conflict attempts`() {
        val table = "idkit_test_validator_retry_max"
        JdbcFencingTokenValidator(dataSource, tableName = table).initialize()
        val upserts = AtomicInteger()
        val validator = JdbcFencingTokenValidator(
            dataSource.failingStatements("INSERT INTO $table", upserts, failFirst = Int.MAX_VALUE, sqlState = "23505"),
            tableName = table,
        )

        assertThrows<SQLException> { validator.accept("validator-max", 3) }
        assertEquals(8, upserts.get())
    }

    /**
     * Makes `executeUpdate` fail with [sqlState] on prepared statements whose SQL starts with
     * [sqlPrefix], for the first [failFirst] executions; [counter] counts every execution.
     */
    private fun DataSource.failingStatements(
        sqlPrefix: String,
        counter: AtomicInteger,
        failFirst: Int,
        sqlState: String,
        vendorCode: Int = 0,
    ): DataSource = wrapConnections { connection ->
        proxy<java.sql.Connection>(connection) { method, args, invoke ->
            val result = invoke()
            if (method.name == "prepareStatement" && (args?.get(0) as? String)?.startsWith(sqlPrefix) == true) {
                val statement = result as java.sql.PreparedStatement
                proxy<java.sql.PreparedStatement>(statement) { statementMethod, _, invokeStatement ->
                    if (statementMethod.name == "executeUpdate" && counter.incrementAndGet() <= failFirst) {
                        throw SQLException("simulated conflict", sqlState, vendorCode)
                    }
                    invokeStatement()
                }
            } else {
                result
            }
        }
    }

    /** Makes every `commit()` fail with [sqlState]; [counter] counts commit calls. */
    private fun DataSource.failingCommits(counter: AtomicInteger, sqlState: String): DataSource =
        wrapConnections { connection ->
            proxy<java.sql.Connection>(connection) { method, _, invoke ->
                if (method.name == "commit") {
                    counter.incrementAndGet()
                    throw SQLException("simulated serialization failure", sqlState)
                }
                invoke()
            }
        }

    private fun DataSource.wrapConnections(wrap: (java.sql.Connection) -> java.sql.Connection): DataSource {
        val delegate = this
        return proxy<DataSource>(delegate) { method, _, invoke ->
            val result = invoke()
            if (method.name == "getConnection") wrap(result as java.sql.Connection) else result
        }
    }

    /** JDK proxy for interface [T]; `invoke()` calls through to [target], unwrapping reflection. */
    private inline fun <reified T : Any> proxy(
        target: T,
        crossinline handler: (java.lang.reflect.Method, Array<out Any?>?, () -> Any?) -> Any?,
    ): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        handler(method, args) {
            try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        }
    } as T

    /** Hands out one physical connection whose `close()` is a no-op, like a pool would. */
    private fun java.sql.Connection.asSingleConnectionPool(): DataSource {
        val physical = this
        val handle = Proxy.newProxyInstance(
            java.sql.Connection::class.java.classLoader,
            arrayOf(java.sql.Connection::class.java),
        ) { _, method, args ->
            if (method.name == "close") return@newProxyInstance null
            try {
                method.invoke(physical, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        } as java.sql.Connection
        return Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
        ) { _, method, _ ->
            if (method.name == "getConnection") handle else throw UnsupportedOperationException(method.name)
        } as DataSource
    }

    /** Counts `Connection.createStatement()` calls, which the store uses only for DDL. */
    private fun DataSource.countingCreateStatement(counter: AtomicInteger): DataSource {
        val delegate = this
        return Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
        ) { _, method, args ->
            val result = method.invoke(delegate, *(args ?: emptyArray()))
            if (method.name != "getConnection") return@newProxyInstance result
            val connection = result as java.sql.Connection
            Proxy.newProxyInstance(
                java.sql.Connection::class.java.classLoader,
                arrayOf(java.sql.Connection::class.java),
            ) { _, connectionMethod, connectionArgs ->
                if (connectionMethod.name == "createStatement") counter.incrementAndGet()
                try {
                    connectionMethod.invoke(connection, *(connectionArgs ?: emptyArray()))
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as DataSource
    }

    private fun DataSource.withConnectionFailure(failed: AtomicBoolean): DataSource {
        val delegate = this
        return Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
        ) { _, method, args ->
            if (method.name == "getConnection" && failed.get()) {
                throw SQLException("simulated database outage")
            }
            method.invoke(delegate, *(args ?: emptyArray()))
        } as DataSource
    }
}
