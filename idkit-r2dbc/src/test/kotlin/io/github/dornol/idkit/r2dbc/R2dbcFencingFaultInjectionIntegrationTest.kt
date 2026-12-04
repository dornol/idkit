package io.github.dornol.idkit.r2dbc

import io.github.dornol.idkit.worker.FencedOperationResult
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.R2dbcBadGrammarException
import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import io.r2dbc.spi.R2dbcRollbackException
import io.r2dbc.spi.Statement
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Drives the fencing retry rules deterministically: a [FaultInjectingConnectionFactory] around a
 * real PostgreSQL makes chosen statements (or the commit) fail, so each test knows exactly how many
 * attempts ran. The concurrency tests in the contract suite show races are survived; these show
 * which failures are retried, how often, and that a side effect never runs twice.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class R2dbcFencingFaultInjectionIntegrationTest {
    private lateinit var postgres: GenericContainer<*>
    private lateinit var database: ConnectionFactory
    private val tables = AtomicInteger()

    @BeforeAll
    fun start() {
        val available = runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
        if (!available && System.getProperty("idkit.requireIntegrationTests").toBoolean()) {
            error("Docker is required for R2DBC integration tests")
        }
        assumeTrue(available, "Docker is unavailable; skipping R2DBC integration tests")
        postgres = GenericContainer(DockerImageName.parse("postgres:16-alpine"))
            .withEnv("POSTGRES_DB", "idkit")
            .withEnv("POSTGRES_USER", "idkit")
            .withEnv("POSTGRES_PASSWORD", "idkit")
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
        postgres.start()
        database = ConnectionFactories.get("r2dbc:postgresql://idkit:idkit@${postgres.host}:${postgres.getMappedPort(5432)}/idkit")
    }

    @AfterAll
    fun stop() {
        if (::postgres.isInitialized) postgres.stop()
    }

    // --- Fixture -------------------------------------------------------------------------------

    private class Rule(val sqlContains: String, val failures: AtomicInteger, val failure: () -> Throwable)

    /** Wraps a factory; statements whose SQL matches a rule fail while the rule has failures left. */
    private class FaultInjectingConnectionFactory(private val delegate: ConnectionFactory) : ConnectionFactory {
        val rules = mutableListOf<Rule>()
        var commitFailure: (() -> Throwable)? = null
        val executed = mutableListOf<String>()

        fun failStatement(sqlContains: String, times: Int, failure: () -> Throwable) {
            rules += Rule(sqlContains, AtomicInteger(times), failure)
        }

        fun executions(sqlContains: String) = synchronized(executed) { executed.count { sqlContains in it } }

        override fun create(): Publisher<out Connection> = Mono.from(delegate.create()).map { wrap(it) }

        override fun getMetadata(): ConnectionFactoryMetadata = delegate.metadata

        private fun wrap(connection: Connection): Connection = proxy(connection) { method, args ->
            when (method.name) {
                "createStatement" -> wrap(invoke(connection, method, args) as Statement, args!![0] as String)
                "commitTransaction" -> commitFailure?.let { Mono.error<Void>(it()) } ?: invoke(connection, method, args)
                else -> invoke(connection, method, args)
            }
        }

        private fun wrap(statement: Statement, sql: String): Statement {
            lateinit var self: Statement
            self = proxy(statement) { method, args ->
                if (method.name == "execute") {
                    synchronized(executed) { executed += sql }
                    val rule = rules.firstOrNull { it.sqlContains in sql && it.failures.getAndDecrement() > 0 }
                    if (rule != null) Mono.error<Nothing>(rule.failure()) else invoke(statement, method, args)
                } else {
                    // Keep the fluent bind(...) chain on the proxy, so execute() is still seen.
                    invoke(statement, method, args).let { if (it === statement) self else it }
                }
            }
            return self
        }

        private inline fun <reified T : Any> proxy(target: T, crossinline handler: (Method, Array<Any?>?) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                handler(method, args)
            } as T

        private fun invoke(target: Any, method: Method, args: Array<Any?>?): Any? = try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun faulty() = FaultInjectingConnectionFactory(database)

    private fun table() = "idkit_fault_${tables.incrementAndGet()}"

    private fun deadlock() = R2dbcRollbackException("injected deadlock", "40001", 0)

    /** The PostgreSQL compare-and-set upsert that advances a fencing token. */
    private val advance = "ON CONFLICT (resource_key)"

    private fun count(sql: String): Long = Mono.usingWhen(
        Mono.from<Connection>(database.create()),
        { connection ->
            Flux.from(connection.createStatement(sql).execute())
                .flatMap { result -> Flux.from(result.map { row, _ -> (row.get(0) as Number).toLong() }) }
                .next()
        },
        { connection -> connection.close() },
    ).block(Duration.ofSeconds(10))!!

    private fun effectsTable(): String = table().also { effects ->
        Mono.usingWhen(
            Mono.from<Connection>(database.create()),
            { connection -> Mono.from(connection.createStatement("CREATE TABLE $effects (resource_key VARCHAR(200))").execute()) },
            { connection -> connection.close() },
        ).block(Duration.ofSeconds(10))
    }

    private fun insertInto(effects: String, calls: AtomicInteger) = java.util.function.Function<Connection, Publisher<*>> { connection ->
        calls.incrementAndGet()
        connection.createStatement("INSERT INTO $effects (resource_key) VALUES ($1)").bind(0, "effect").execute()
    }

    // --- Executor ------------------------------------------------------------------------------

    @Test
    fun `an advance conflict is retried and the side effect then runs once`() {
        val factory = faulty()
        val table = table()
        R2dbcFencedOperationExecutor(database, tableName = table).initialize()
        val executor = R2dbcFencedOperationExecutor(factory, tableName = table)
        val effects = effectsTable()
        val calls = AtomicInteger()
        factory.failStatement(advance, times = 2, failure = ::deadlock)

        val result = executor.executeWithConnection("order", 5, insertInto(effects, calls)).block(Duration.ofSeconds(10))

        assertEquals(FencedOperationResult.APPLIED, result)
        assertEquals(3, factory.executions(advance))
        assertEquals(1, calls.get())
        assertEquals(1L, count("SELECT COUNT(*) FROM $effects"))
        assertEquals(5L, R2dbcFencingTokenValidator(database, tableName = table).current("order"))
    }

    @Test
    fun `the executor gives up after the maximum attempts with the original failure`() {
        val factory = faulty()
        val table = table()
        R2dbcFencedOperationExecutor(database, tableName = table).initialize()
        val executor = R2dbcFencedOperationExecutor(factory, tableName = table)
        val calls = AtomicInteger()
        val conflict = deadlock()
        factory.failStatement(advance, times = Int.MAX_VALUE) { conflict }

        val failure = assertThrows<R2dbcRollbackException> {
            executor.executeWithConnection("order", 5, insertInto(effectsTable(), calls)).block(Duration.ofSeconds(30))
        }

        assertSame(conflict, failure)
        assertEquals(MAX_CONFLICT_ATTEMPTS, factory.executions(advance))
        assertEquals(0, calls.get())
        assertNull(R2dbcFencingTokenValidator(database, tableName = table).current("order"))
    }

    @Test
    fun `non-conflict and deterministic failures while advancing are not retried`() {
        for (failure in listOf<() -> Throwable>(
            { R2dbcBadGrammarException("bad grammar", "42601", 0) },
            { R2dbcDataIntegrityViolationException("not null", "23502", 0) },
            { IllegalStateException("not an R2DBC failure") },
        )) {
            val factory = faulty()
            val table = table()
            R2dbcFencedOperationExecutor(database, tableName = table).initialize()
            val calls = AtomicInteger()
            factory.failStatement(advance, times = Int.MAX_VALUE, failure = failure)
            val thrown = assertThrows<Throwable> {
                R2dbcFencedOperationExecutor(factory, tableName = table)
                    .executeWithConnection("order", 5, insertInto(effectsTable(), calls))
                    .block(Duration.ofSeconds(10))
            }
            assertEquals(failure()::class, thrown::class)
            assertEquals(1, factory.executions(advance), thrown.toString())
            assertEquals(0, calls.get())
        }
    }

    @Test
    fun `a conflict at commit is never retried and rolls the side effect back`() {
        val factory = faulty()
        val table = table()
        R2dbcFencedOperationExecutor(database, tableName = table).initialize()
        val effects = effectsTable()
        val calls = AtomicInteger()
        factory.commitFailure = ::deadlock

        assertThrows<R2dbcRollbackException> {
            R2dbcFencedOperationExecutor(factory, tableName = table)
                .executeWithConnection("order", 5, insertInto(effects, calls))
                .block(Duration.ofSeconds(10))
        }

        assertEquals(1, calls.get())
        assertEquals(1, factory.executions(advance))
        assertEquals(0L, count("SELECT COUNT(*) FROM $effects"))
        assertNull(R2dbcFencingTokenValidator(database, tableName = table).current("order"))
    }

    @Test
    fun `a stale token never invokes the side effect`() {
        val table = table()
        val executor = R2dbcFencedOperationExecutor(database, tableName = table).also { it.initialize() }
        val calls = AtomicInteger()
        val effects = effectsTable()
        executor.executeWithConnection("order", 9, insertInto(effects, calls)).block(Duration.ofSeconds(10))
        for (stale in listOf(9L, 8L, 1L)) {
            val result = executor.executeWithConnection("order", stale, insertInto(effects, calls)).block(Duration.ofSeconds(10))
            assertEquals(FencedOperationResult.REJECTED_STALE, result)
        }
        assertEquals(1, calls.get())
        assertEquals(1L, count("SELECT COUNT(*) FROM $effects"))
    }

    @Test
    fun `a side effect may emit values other than Results`() {
        val executor = R2dbcFencedOperationExecutor(database, tableName = table()).also { it.initialize() }
        val result = executor.executeWithConnection("order", 1) { Flux.just("a", 1, 2.0) }.block(Duration.ofSeconds(10))
        assertEquals(FencedOperationResult.APPLIED, result)
    }

    @Test
    fun `the returned Mono opens no connection until it is subscribed`() {
        val opened = AtomicInteger()
        val counting = object : ConnectionFactory {
            override fun create(): Publisher<out Connection> = Mono.defer { opened.incrementAndGet(); Mono.from(database.create()) }
            override fun getMetadata(): ConnectionFactoryMetadata = database.metadata
        }
        val table = table()
        R2dbcFencedOperationExecutor(database, tableName = table).initialize()
        val pending = R2dbcFencedOperationExecutor(counting, tableName = table).executeWithConnection("order", 1) { Mono.empty<Unit>() }
        assertEquals(0, opened.get())
        assertEquals(FencedOperationResult.APPLIED, pending.block(Duration.ofSeconds(10)))
        assertEquals(1, opened.get())
    }

    // --- Validator -----------------------------------------------------------------------------

    @Test
    fun `the validator retries a conflict and then accepts once`() {
        val factory = faulty()
        val table = table()
        R2dbcFencingTokenValidator(database, tableName = table).initialize()
        factory.failStatement(advance, times = 3, failure = ::deadlock)
        val validator = R2dbcFencingTokenValidator(factory, tableName = table)

        assertTrue(validator.accept("job", 4))
        assertEquals(4, factory.executions(advance))
        assertEquals(4L, validator.current("job"))
    }

    @Test
    fun `the validator gives up after the maximum attempts`() {
        val factory = faulty()
        val table = table()
        R2dbcFencingTokenValidator(database, tableName = table).initialize()
        factory.failStatement(advance, times = Int.MAX_VALUE, failure = ::deadlock)

        assertThrows<R2dbcRollbackException> { R2dbcFencingTokenValidator(factory, tableName = table).accept("job", 4) }
        assertEquals(MAX_CONFLICT_ATTEMPTS, factory.executions(advance))
        assertNull(R2dbcFencingTokenValidator(database, tableName = table).current("job"))
    }
}
