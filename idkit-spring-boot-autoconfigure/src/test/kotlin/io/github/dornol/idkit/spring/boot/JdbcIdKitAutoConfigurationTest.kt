package io.github.dornol.idkit.spring.boot

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.jdbc.JdbcLeaseDialect
import io.github.dornol.idkit.jdbc.JdbcWorkerIdLeaseStore
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import org.assertj.core.api.Assertions.assertThat
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import javax.sql.DataSource

class JdbcIdKitAutoConfigurationTest {

    /** A private in-memory H2 database in PostgreSQL mode, so the PostgreSQL dialect runs as-is. */
    private fun h2(): JdbcDataSource = JdbcDataSource().apply {
        setURL("jdbc:h2:mem:idkit_jdbc_${UUID.randomUUID().toString().replace("-", "")};DB_CLOSE_DELAY=-1;MODE=PostgreSQL")
    }

    private fun runner(dataSource: DataSource = h2()) = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                JdbcIdKitAutoConfiguration::class.java,
                R2dbcIdKitAutoConfiguration::class.java,
                RedisIdKitAutoConfiguration::class.java,
            ),
        )
        .withBean(DataSource::class.java, Supplier { dataSource })
        .withPropertyValues(
            "idkit.backend=jdbc",
            "idkit.worker-count=4",
            "idkit.owner=jdbc-test",
            "idkit.jdbc.auto-initialize=true",
        )

    private fun count(dataSource: DataSource, sql: String): Long =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result -> result.next(); result.getLong(1) }
            }
        }

    private fun tableExists(dataSource: DataSource, table: String): Boolean =
        count(dataSource, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME) = '$table'") > 0

    /** Fails the first [failures] `getConnection` calls like a database that is still starting. */
    private fun DataSource.failingFirst(failures: Int, calls: AtomicInteger = AtomicInteger()): DataSource {
        val delegate = this
        return Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, method, args ->
            if (method.name == "getConnection" && calls.incrementAndGet() <= failures) {
                throw SQLException("connection refused", "08001")
            }
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        } as DataSource
    }

    /** Captures what [JdbcIdKitAutoConfiguration] logs at WARN and above while [block] runs. */
    private fun warnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(JdbcIdKitAutoConfiguration::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }
    }

    private fun JdbcWorkerIdLeaseStore.dialect(): JdbcLeaseDialect =
        JdbcWorkerIdLeaseStore::class.java.getDeclaredField("dialect").apply { isAccessible = true }.get(this) as JdbcLeaseDialect

    @Test
    fun `jdbc backend creates the store, lease and a recovering generator`() {
        val dataSource = h2()
        runner(dataSource).withPropertyValues("idkit.jdbc.validate-schema=true").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(JdbcWorkerIdLeaseStore::class.java)
            val generator = context.getBean(IdGenerator::class.java)
            assertThat(generator).isInstanceOf(RecoveringLeasedIdGenerator::class.java)
            val ids = List(1_000) { generator.nextId() as Long }
            assertThat(ids.toSet()).hasSize(1_000)
            assertThat(ids).isSorted()

            val lease = context.getBean(WorkerIdLease::class.java)
            assertThat(lease.fencingToken).isEqualTo(1L)
            val store = context.getBean(JdbcWorkerIdLeaseStore::class.java)
            assertThat(store.inspect(lease.workerId, 0)!!.owner).isEqualTo("jdbc-test")
        }
        assertThat(count(dataSource, "SELECT COUNT(*) FROM idkit_worker_lease WHERE owner_token IS NOT NULL")).isZero()
        assertThat(count(dataSource, "SELECT COUNT(*) FROM idkit_worker_lease")).isEqualTo(4L)
    }

    @Test
    fun `the lease namespace selects its own table`() {
        val dataSource = h2()
        runner(dataSource).withPropertyValues("idkit.lease-namespace=tenant_a").run { context ->
            assertThat(context).hasNotFailed()
        }
        assertThat(tableExists(dataSource, "idkit_worker_lease_tenant_a")).isTrue()
        assertThat(tableExists(dataSource, "idkit_worker_lease")).isFalse()
    }

    @Test
    fun `data-source-bean-name picks the dedicated DataSource`() {
        val primary = h2()
        val dedicated = h2()
        runner(primary)
            .withBean("idkitDataSource", DataSource::class.java, Supplier<DataSource> { dedicated })
            .withPropertyValues("idkit.jdbc.data-source-bean-name=idkitDataSource")
            .run { context ->
                assertThat(context).hasNotFailed()
                context.getBean(IdGenerator::class.java).nextId()
            }
        assertThat(tableExists(dedicated, "idkit_worker_lease")).isTrue()
        assertThat(tableExists(primary, "idkit_worker_lease")).isFalse()
    }

    @Test
    fun `an unknown data-source-bean-name fails startup`() {
        runner().withPropertyValues("idkit.jdbc.data-source-bean-name=missing").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).rootCause().hasMessageContaining("missing")
        }
    }

    @ParameterizedTest
    @CsvSource("postgresql, POSTGRESQL", "mysql, MYSQL", "mariadb, MARIADB", "mssql, MSSQL", "oracle, ORACLE")
    fun `the dialect property selects the matching JDBC dialect`(property: String, expected: String) {
        val expectedDialect = JdbcLeaseDialect::class.java.getField(expected).get(null)
        // Lazy beans: only the store is built, so no SQL of a foreign dialect runs on H2.
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JdbcIdKitAutoConfiguration::class.java))
            .withBean(LazyInitializationBeanFactoryPostProcessor::class.java)
            .withBean(DataSource::class.java, Supplier<DataSource> { h2() })
            .withPropertyValues("idkit.backend=jdbc", "idkit.jdbc.dialect=$property")
            .run { context ->
                val store = context.getBean(JdbcWorkerIdLeaseStore::class.java)
                assertThat(store.dialect()).isSameAs(expectedDialect)
            }
    }

    @Test
    fun `startup retries a database that refuses connections at first`() {
        val calls = AtomicInteger()
        val dataSource = h2()
        // auto-initialize runs before acquisition and would hit the outage first; create the
        // table up front so the retry under test is the acquisition one.
        runner(dataSource).run { context -> assertThat(context).hasNotFailed() }
        val logged = warnings {
            runner(dataSource.failingFirst(2, calls))
                .withPropertyValues("idkit.jdbc.auto-initialize=false", "idkit.acquisition-attempts=3", "idkit.acquisition-retry-delay=0ms")
                .run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context.getBean(WorkerIdLease::class.java).isValid).isTrue()
                }
        }
        assertThat(calls.get()).isGreaterThan(2)
        assertThat(logged).containsExactly(
            "idkit JDBC lease acquisition attempt 1 failed; retrying=true",
            "idkit JDBC lease acquisition attempt 2 failed; retrying=true",
        )
    }

    @Test
    fun `startup fails with the last database error once every attempt failed`() {
        val logged = warnings {
            runner(h2().failingFirst(Int.MAX_VALUE))
                .withPropertyValues("idkit.jdbc.auto-initialize=false", "idkit.acquisition-attempts=2", "idkit.acquisition-retry-delay=0ms")
                .run { context ->
                    assertThat(context).hasFailed()
                    assertThat(context.startupFailure).rootCause()
                        .hasMessageContaining("No idkit JDBC worker identity is available")
                        .hasMessageContaining("lastFailure=connection refused")
                }
        }
        assertThat(logged).containsExactly(
            "idkit JDBC lease acquisition attempt 1 failed; retrying=true",
            "idkit JDBC lease acquisition attempt 2 failed; retrying=false",
        )
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "idkit.jdbc.clock-skew-allowance=-1s | idkit.jdbc.clock-skew-allowance must not be negative",
            "idkit.heartbeat-interval=0s         | idkit.heartbeat-interval must be positive",
            "idkit.lease-namespace=bad-name      | idkit.lease-namespace must be a simple identifier",
            "idkit.worker-count=0                | idkit.worker-count must be > 0",
        ],
    )
    fun `an invalid setting fails startup with its property name and opens no connection`(setting: String, message: String) {
        val calls = AtomicInteger()
        runner(h2().failingFirst(0, calls))
            .withPropertyValues(setting)
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessage(message)
            }
        assertThat(calls.get()).isZero()
    }

    @Test
    fun `invalid JDBC settings fail startup before any lease is acquired`() {
        val calls = AtomicInteger()
        runner(h2().failingFirst(0, calls))
            .withPropertyValues("idkit.jdbc.clock-skew-allowance=-1s")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause()
                    .hasMessage("idkit.jdbc.clock-skew-allowance must not be negative")
            }
        assertThat(calls.get()).isZero()
    }
}
