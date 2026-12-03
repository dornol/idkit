package io.github.dornol.idkit.r2dbc

/**
 * Metrics sink for [R2dbcWorkerIdLeaseStore], kept free of a metrics library dependency.
 *
 * @since 4.0.0
 */
interface R2dbcLeaseMetrics {
    fun acquired()
    fun acquisitionFailed()
    fun heartbeatSucceeded()
    fun heartbeatFailed()
    fun released()
    fun activeLeases(count: Int)
}

/** Discards every event. */
object NoopR2dbcLeaseMetrics : R2dbcLeaseMetrics {
    override fun acquired() = Unit
    override fun acquisitionFailed() = Unit
    override fun heartbeatSucceeded() = Unit
    override fun heartbeatFailed() = Unit
    override fun released() = Unit
    override fun activeLeases(count: Int) = Unit
}
