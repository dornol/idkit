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
    fun `SQL Server renders zero-based named markers`() {
        assertEquals("UPDATE t SET a = @P0 WHERE b = @P1", R2dbcLeaseDialect.MSSQL.render("UPDATE t SET a = ? WHERE b = ?"))
    }

    @Test
    fun `SQL Server locks through table hints and the others through FOR UPDATE`() {
        assertEquals("t WITH (UPDLOCK, ROWLOCK, HOLDLOCK)", R2dbcLeaseDialect.MSSQL.fromTableSql("t"))
        assertEquals("", R2dbcLeaseDialect.MSSQL.lockSuffix)
        for (dialect in R2dbcLeaseDialect.entries - R2dbcLeaseDialect.MSSQL) {
            assertEquals("t", dialect.fromTableSql("t"), dialect.name)
            assertEquals("FOR UPDATE", dialect.lockSuffix, dialect.name)
        }
    }

    @Test
    fun `only MySQL and MariaDB lack an atomic fencing upsert`() {
        for (dialect in R2dbcLeaseDialect.entries) {
            assertEquals(dialect.isMySqlFamily, dialect.advanceFencingTokenSql("f") == null, dialect.name)
            assertTrue("resource_key" in dialect.createFencingTableSql("f"), dialect.name)
        }
    }

    @Test
    fun `MySQL and MariaDB keep question marks`() {
        val sql = "UPDATE t SET a = ? WHERE b = ?"
        assertEquals(sql, R2dbcLeaseDialect.MYSQL.render(sql))
        assertEquals(sql, R2dbcLeaseDialect.MARIADB.render(sql))
        assertEquals(sql, R2dbcLeaseDialect.ORACLE.render(sql))
    }

    @Test
    fun `migrationSql renders numeric literals for every dialect`() {
        for (dialect in R2dbcLeaseDialect.entries) {
            val store = R2dbcWorkerIdLeaseStore(unusedFactory, scheduler, dialect, tableName = "lease_table")
            val statements = store.migrationSql(workerCount = 2, datacenterId = 7)
            assertTrue("CREATE TABLE" in statements[0] && "lease_table" in statements[0], statements[0])
            assertTrue(statements[0].contains("fencing_token"), statements[0])
            // The fencing-column upgrade is included only where it can be re-run safely.
            val upgrade = if (dialect.addFencingTokenIsIdempotent) 1 else 0
            assertEquals(1 + upgrade + 2, statements.size, dialect.name)
            assertEquals(dialect != R2dbcLeaseDialect.MYSQL && dialect != R2dbcLeaseDialect.MARIADB, upgrade == 1, dialect.name)
            val inserts = statements.takeLast(2)
            assertTrue(inserts[0].contains("7") && inserts[0].contains("0"), inserts[0])
            assertTrue(inserts[1].contains("7") && inserts[1].contains("1"), inserts[1])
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
