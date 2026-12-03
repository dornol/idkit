package io.github.dornol.idkit.jdbc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import javax.sql.DataSource

class JdbcMigrationSqlTest {
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val unusedDataSource: DataSource = java.lang.reflect.Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(DataSource::class.java),
    ) { _, _, _ -> throw AssertionError("no database expected") } as DataSource

    private fun script(dialect: JdbcLeaseDialect) =
        JdbcWorkerIdLeaseStore(unusedDataSource, scheduler, dialect, tableName = "lease").migrationSql(2, 7)

    @Test
    fun `MySQL and MariaDB scripts do not repeat ADD COLUMN on a new table`() {
        for (dialect in listOf(JdbcLeaseDialect.MYSQL, JdbcLeaseDialect.MARIADB)) {
            val statements = script(dialect)
            assertTrue(statements.none { it.startsWith("ALTER") }, statements.toString())
            assertTrue(statements[0].contains("fencing_token"), statements[0])
            assertEquals(3, statements.size)
        }
    }

    @Test
    fun `idempotent fencing-column upgrades stay in the script`() {
        assertTrue(script(JdbcLeaseDialect.POSTGRESQL)[1].contains("ADD COLUMN IF NOT EXISTS fencing_token"))
        assertTrue(script(JdbcLeaseDialect.MSSQL)[1].contains("COL_LENGTH"))
        assertTrue(script(JdbcLeaseDialect.ORACLE)[1].contains("-1430"))
    }

    @Test
    fun `worker rows are rendered as numeric literals`() {
        for (dialect in listOf(JdbcLeaseDialect.POSTGRESQL, JdbcLeaseDialect.MYSQL, JdbcLeaseDialect.MSSQL, JdbcLeaseDialect.ORACLE)) {
            val inserts = script(dialect).takeLast(2)
            assertTrue(inserts.none { '?' in it }, inserts.toString())
            assertTrue(inserts[0].contains("7") && inserts[0].contains("0"), inserts[0])
        }
    }
}
