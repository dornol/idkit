package io.github.dornol.idkit.r2dbc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class R2dbcLeaseStatusTest {
    private fun status(owner: String?, leaseUntil: Long?, observedAt: Long = 1_000) =
        R2dbcLeaseStatus(2, 3, owner, owner?.let { "fingerprint" }, 4L, leaseUntil, observedAtMillis = observedAt)

    @Test
    fun `a live lease is held and reports its remaining ttl`() {
        val held = status("node", leaseUntil = 1_500)
        assertTrue(held.isHeld)
        assertEquals(500, held.remainingTtlMillis)
    }

    @Test
    fun `a lease is no longer held at or after its deadline`() {
        assertFalse(status("node", leaseUntil = 1_000).isHeld, "the deadline itself is already expired")
        assertEquals(0, status("node", leaseUntil = 1_000).remainingTtlMillis)
        assertFalse(status("node", leaseUntil = 999).isHeld)
        assertEquals(0, status("node", leaseUntil = 999).remainingTtlMillis, "remaining ttl is never negative")
    }

    @Test
    fun `a row without owner or deadline is not held`() {
        assertFalse(status(owner = null, leaseUntil = null).isHeld)
        assertEquals(0, status(owner = null, leaseUntil = null).remainingTtlMillis)
        assertFalse(status(owner = null, leaseUntil = 5_000).isHeld, "a deadline without an owner is a released row")
        assertFalse(status(owner = "node", leaseUntil = null).isHeld)
    }
}
