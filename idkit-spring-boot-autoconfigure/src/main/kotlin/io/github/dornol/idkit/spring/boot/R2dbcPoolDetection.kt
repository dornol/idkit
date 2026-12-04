package io.github.dornol.idkit.spring.boot

import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Wrapped

/**
 * Tells whether a `ConnectionFactory` hands out pooled connections. Without a pool every lease
 * heartbeat and every fenced operation opens (and authenticates) a new connection.
 *
 * Detection is by class name, so `r2dbc-pool` stays optional, and follows `Wrapped.unwrap()` so
 * Spring's `TransactionAwareConnectionFactoryProxy` and other delegating wrappers are seen through.
 * The pool's own metadata delegates to the driver, so it cannot be used.
 */
internal object R2dbcPoolDetection {
    internal const val POOL_CLASS_NAME = "io.r2dbc.pool.ConnectionPool"

    /** Guards against wrappers that unwrap to themselves or to each other. */
    private const val MAX_UNWRAP_DEPTH = 16

    fun isPooled(connectionFactory: ConnectionFactory): Boolean {
        var current: Any? = connectionFactory
        repeat(MAX_UNWRAP_DEPTH) {
            val candidate = current ?: return false
            if (isPool(candidate.javaClass)) return true
            val next = (candidate as? Wrapped<*>)?.unwrap()
            if (next == null || next === candidate) return false
            current = next
        }
        return false
    }

    private fun isPool(type: Class<*>): Boolean =
        generateSequence(type) { it.superclass }.any { it.name == POOL_CLASS_NAME }
}
