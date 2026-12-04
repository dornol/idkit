package io.github.dornol.idkit.redis

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RedisLeaseStatusTest {
    private fun status(owner: String?, remainingTtlMillis: Long) =
        RedisLeaseStatus(2, 3, owner, owner?.let { "fingerprint" }, 4L, remainingTtlMillis)

    @Test
    fun `an owned key with a positive ttl is held`() {
        assertTrue(status("node", remainingTtlMillis = 1).isHeld)
        assertTrue(status("node", remainingTtlMillis = 30_000).isHeld)
    }

    @Test
    fun `an owned key without remaining ttl is not held`() {
        // Redis reports -2 for a missing key and -1 for a key without expiry; neither is a live lease.
        for (ttl in listOf(0L, -1L, -2L)) {
            assertFalse(status("node", remainingTtlMillis = ttl).isHeld, "ttl=$ttl")
        }
    }

    @Test
    fun `a key without owner is not held even with a ttl`() {
        assertFalse(status(owner = null, remainingTtlMillis = 30_000).isHeld)
        assertFalse(status(owner = null, remainingTtlMillis = 0).isHeld)
    }
}
