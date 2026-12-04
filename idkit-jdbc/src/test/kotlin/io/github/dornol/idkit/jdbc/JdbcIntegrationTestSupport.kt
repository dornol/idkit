package io.github.dornol.idkit.jdbc

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.DockerClientFactory
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

// Test plumbing shared by the JDBC integration suites: JDK proxies that inject failures into a
// real DataSource, and polling helpers.

internal fun eventually(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (System.nanoTime() < deadline) {
        if (condition()) return
        Thread.sleep(25)
    }
    assertTrue(condition(), "condition not met within $timeoutMillis ms")
}

/** Skips the calling suite without Docker, or fails it when CI requires integration tests. */
internal fun requireDocker(suite: String) {
    val available = runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
    if (!available && System.getProperty("idkit.requireIntegrationTests").toBoolean()) {
        error("Docker is required for $suite")
    }
    assumeTrue(available, "Docker is unavailable; skipping $suite")
}

/**
 * Makes `executeUpdate` fail with [sqlState] on prepared statements whose SQL starts with
 * [sqlPrefix], for the first [failFirst] executions; [counter] counts every execution.
 */
internal fun DataSource.failingStatements(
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
internal fun DataSource.failingCommits(counter: AtomicInteger, sqlState: String): DataSource =
    wrapConnections { connection ->
        proxy<java.sql.Connection>(connection) { method, _, invoke ->
            if (method.name == "commit") {
                counter.incrementAndGet()
                throw SQLException("simulated serialization failure", sqlState)
            }
            invoke()
        }
    }

internal fun DataSource.wrapConnections(wrap: (java.sql.Connection) -> java.sql.Connection): DataSource {
    val delegate = this
    return proxy<DataSource>(delegate) { method, _, invoke ->
        val result = invoke()
        if (method.name == "getConnection") wrap(result as java.sql.Connection) else result
    }
}

/** JDK proxy for interface [T]; `invoke()` calls through to [target], unwrapping reflection. */
internal inline fun <reified T : Any> proxy(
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
internal fun java.sql.Connection.asSingleConnectionPool(): DataSource {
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
internal fun DataSource.countingCreateStatement(counter: AtomicInteger): DataSource {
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

internal fun DataSource.withConnectionFailure(failed: AtomicBoolean): DataSource {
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

/** Calls [hook] with the SQL of every prepared statement right before it executes. */
internal fun DataSource.beforeStatements(hook: (String) -> Unit): DataSource = wrapConnections { connection ->
    proxy<java.sql.Connection>(connection) { method, args, invoke ->
        val result = invoke()
        val sql = args?.firstOrNull() as? String
        if (method.name == "prepareStatement" && sql != null) {
            proxy<java.sql.PreparedStatement>(result as java.sql.PreparedStatement) { statementMethod, _, invokeStatement ->
                if (statementMethod.name in setOf("execute", "executeQuery", "executeUpdate")) hook(sql)
                invokeStatement()
            }
        } else {
            result
        }
    }
}
