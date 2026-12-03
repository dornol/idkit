package io.github.dornol.idkit.r2dbc

/**
 * A point-in-time view of one R2DBC worker lease row.
 *
 * @since 4.0.0
 */
data class R2dbcLeaseStatus(
    val workerId: Int,
    val datacenterId: Int,
    /** Owner name only; the random token is intentionally never exposed. */
    val owner: String?,
    val tokenFingerprint: String?,
    val fencingToken: Long,
    val leaseUntilMillis: Long?,
    val observedAtMillis: Long,
) {
    val isHeld: Boolean
        get() = owner != null && leaseUntilMillis != null && leaseUntilMillis > observedAtMillis

    val remainingTtlMillis: Long
        get() = ((leaseUntilMillis ?: 0L) - observedAtMillis).coerceAtLeast(0L)
}
