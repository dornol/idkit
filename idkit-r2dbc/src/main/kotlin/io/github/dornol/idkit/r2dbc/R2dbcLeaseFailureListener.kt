package io.github.dornol.idkit.r2dbc

/**
 * Receives heartbeat failures and lease-loss events from an R2DBC-backed lease.
 *
 * @since 4.0.0
 */
fun interface R2dbcLeaseFailureListener {
    fun onFailure(workerId: Int, datacenterId: Int, cause: Throwable)
}
