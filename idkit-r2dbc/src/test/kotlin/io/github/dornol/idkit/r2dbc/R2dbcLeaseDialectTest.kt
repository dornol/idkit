package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.concurrent.Executors

class R2dbcLeaseDialectTest {

    private val unusedFactory = object : ConnectionFactory {
        override fun create(): Publisher<out Connection> = Mono.error(AssertionError("no database expected"))
        override fun getMetadata(): ConnectionFactoryMetadata = ConnectionFactoryMetadata { "none" }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @Test
    fun `PostgreSQL renders numbered bind markers`() {
        assertEquals(
            "UPDATE t SET a = $1 WHERE b = $2 AND c = $3",
            R2dbcLeaseDialect.POSTGRESQL.render("UPDATE t SET a = ? WHERE b = ? AND c = ?"),
        )
    }

    @Test
    fun `MySQL and MariaDB keep question marks`() {
        val sql = "UPDATE t SET a = ? WHERE b = ?"
        assertEquals(sql, R2dbcLeaseDialect.MYSQL.render(sql))
        assertEquals(sql, R2dbcLeaseDialect.MARIADB.render(sql))
    }

    @Test
    fun `migrationSql renders numeric literals for every dialect`() {
        for (dialect in R2dbcLeaseDialect.entries) {
            val store = R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, dialect, tableName = "lease_table")
            val statements = store.migrationSql(workerCount = 2, datacenterId = 7)
            assertTrue(statements[0].startsWith("CREATE TABLE IF NOT EXISTS lease_table"), statements[0])
            assertTrue(statements[0].contains("fencing_token"), statements[0])
            val inserts = statements.filter { it.startsWith("INSERT") }
            assertEquals(2, inserts.size, dialect.name)
            assertTrue(inserts[0].contains("VALUES (7, 0)"), inserts[0])
            assertTrue(inserts[1].contains("VALUES (7, 1)"), inserts[1])
            // Only PostgreSQL can repeat ADD COLUMN safely; MySQL and MariaDB would fail on a new table.
            val alters = statements.count { it.startsWith("ALTER") }
            assertEquals(if (dialect == R2dbcLeaseDialect.POSTGRESQL) 1 else 0, alters, dialect.name)
            assertTrue(statements.none { '?' in it || '$' in it }, statements.toString())
        }
    }

    @Test
    fun `the lease table matches idkit-jdbc's columns`() {
        for (dialect in R2dbcLeaseDialect.entries) {
            val create = R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, dialect).migrationSql(1)[0]
            for (column in listOf("datacenter_id", "worker_id", "owner_token", "lease_until", "fencing_token")) {
                assertTrue(column in create, "${dialect.name}: $column")
            }
            assertTrue("PRIMARY KEY (datacenter_id, worker_id)" in create, dialect.name)
        }
    }

    @Test
    fun `the constructor rejects unsafe or invalid settings`() {
        assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, tableName = "lease; DROP TABLE x") }
        assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, tableName = "1lease") }
        assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, clockSkewAllowanceMillis = -1) }
        assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, operationTimeout = Duration.ZERO) }
        assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, heartbeatIntervalMillis = 0) }
    }

    @Test
    fun `argument checks run before any database call`() {
        val store = R2dbcWorkerIdLeaseStore(unusedFactory, scheduler)
        assertThrows<IllegalArgumentException> { store.tryAcquire(-1, 0, "o", 1_000) }
        assertThrows<IllegalArgumentException> { store.tryAcquire(0, -1, "o", 1_000) }
        assertThrows<IllegalArgumentException> { store.tryAcquire(0, 0, " ", 1_000) }
        assertThrows<IllegalArgumentException> { store.tryAcquire(0, 0, "o", 0) }
        assertThrows<IllegalArgumentException> { store.initialize(0) }
        assertThrows<IllegalArgumentException> { store.validateSchema(1, -1) }
        assertThrows<IllegalArgumentException> { store.acquireAny(workerCount = 1, owner = "o", acquisitionAttempts = 0) }
        assertThrows<IllegalArgumentException> { store.migrationSql(0) }
    }
}
