package io.github.dornol.idkit.jdbc

import io.github.dornol.idkit.worker.FencedOperationResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Pins the conflict-retry rules of the fencing classes by failing chosen statements of a real
 * PostgreSQL connection. The proxies match PostgreSQL's upsert text (`INSERT INTO ...`), so this
 * suite runs on PostgreSQL only; the retry logic itself is dialect-independent.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcFencingFaultInjectionIntegrationTest {
    private lateinit var postgres: GenericContainer<*>
    private lateinit var dataSource: DataSource

    @BeforeAll
    fun startDatabase() {
        requireDocker("JDBC fault-injection integration tests")
        postgres = GenericContainer(DockerImageName.parse("postgres:16-alpine"))
            .withEnv("POSTGRES_DB", "idkit")
            .withEnv("POSTGRES_USER", "idkit")
            .withEnv("POSTGRES_PASSWORD", "idkit")
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
        postgres.start()
        dataSource = PGSimpleDataSource().apply {
            setServerNames(arrayOf(postgres.host))
            portNumbers = intArrayOf(postgres.getMappedPort(5432))
            databaseName = "idkit"
            user = "idkit"
            password = "idkit"
        }
    }

    @AfterAll
    fun stopDatabase() {
        if (::postgres.isInitialized) postgres.stop()
    }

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
    }}
