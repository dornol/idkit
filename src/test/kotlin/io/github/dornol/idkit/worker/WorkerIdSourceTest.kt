package io.github.dornol.idkit.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class WorkerIdSourceTest {

    // --- hash ----------------------------------------------------------------------------------

    @Test
    fun `hash is deterministic and within bit range`() {
        repeat(100) {
            val v = WorkerIdSource.hash("api-server-01", bits = 10)
            assertTrue(v in 0..1023, "hash out of 10-bit range: $v")
        }
        // Same input always produces same output (JLS-specified String.hashCode).
        assertEquals(WorkerIdSource.hash("x", 10), WorkerIdSource.hash("x", 10))
    }

    @Test
    fun `hash distributes distinct inputs to likely-distinct ids`() {
        val v1 = WorkerIdSource.hash("pod-a", 16)
        val v2 = WorkerIdSource.hash("pod-b", 16)
        val v3 = WorkerIdSource.hash("pod-c", 16)
        // At 16 bits, three distinct hostnames colliding is extremely unlikely.
        assertNotEquals(v1, v2)
        assertNotEquals(v2, v3)
        assertNotEquals(v1, v3)
    }

    @Test
    fun `hash always returns non-negative even for inputs with negative String_hashCode`() {
        // `and` mask zeroes the sign bit, so the output must be in `[0, 2^bits)` regardless of
        // the sign of `value.hashCode()`. Search the input space until we hit a guaranteed
        // negative hashCode (overflow is common once strings grow beyond a handful of chars)
        // and then assert the mask kept the output non-negative.
        var negativeHashInput: String? = null
        for (i in 0 until 100_000) {
            val s = "host-$i-worker"
            if (s.hashCode() < 0) {
                negativeHashInput = s
                break
            }
        }
        val sNeg = requireNotNull(negativeHashInput) {
            "test setup: could not find any input with a negative hashCode in 100k attempts"
        }
        assertTrue(sNeg.hashCode() < 0)
        val id10 = WorkerIdSource.hash(sNeg, 10)
        assertTrue(id10 in 0..1023, "negative-hash input produced out-of-range id $id10")

        // Also sanity-check range across many varied inputs.
        (0 until 1_000).map { "sample-$it" }.forEach { s ->
            assertTrue(WorkerIdSource.hash(s, 10) in 0..1023)
            assertTrue(WorkerIdSource.hash(s, 20) in 0..((1 shl 20) - 1))
        }
    }

    @Test
    fun `hash handles the empty string`() {
        // "".hashCode() == 0 → hash result must be 0 for any bit width.
        assertEquals(0, WorkerIdSource.hash("", 10))
        assertEquals(0, WorkerIdSource.hash("", 1))
    }

    @Test
    fun `hash fully saturates bits for bits equals 1`() {
        // Tiny bit widths must still work — a 1-bit range is {0, 1}, not error.
        val results = (0 until 100).map { WorkerIdSource.hash("h-$it", 1) }.toSet()
        assertTrue(results.size in 1..2, "1-bit hash must produce only 0 or 1: got $results")
    }

    @Test
    fun `hash rejects invalid bits`() {
        assertThrows<IllegalArgumentException> { WorkerIdSource.hash("x", bits = 0) }
        assertThrows<IllegalArgumentException> { WorkerIdSource.hash("x", bits = 32) }
        assertThrows<IllegalArgumentException> { WorkerIdSource.hash("x", bits = -1) }
        assertThrows<IllegalArgumentException> { WorkerIdSource.hash("x", bits = Int.MAX_VALUE) }
    }

    // --- parseOrdinal --------------------------------------------------------------------------

    @Test
    fun `parseOrdinal extracts trailing number from a StatefulSet hostname`() {
        assertEquals(0, WorkerIdSource.parseOrdinal("api-server-0"))
        assertEquals(7, WorkerIdSource.parseOrdinal("api-server-7"))
        assertEquals(123, WorkerIdSource.parseOrdinal("x-y-z-123", bits = 10))
    }

    @Test
    fun `parseOrdinal handles multi-digit and leading-zero ordinals`() {
        assertEquals(12_345, WorkerIdSource.parseOrdinal("pod-12345", bits = 20))
        assertEquals(3, WorkerIdSource.parseOrdinal("api-03"), "leading zero must decode to 3, not 03")
    }

    @Test
    fun `parseOrdinal returns null when there is no trailing digit suffix`() {
        assertNull(WorkerIdSource.parseOrdinal("api-server"))
        assertNull(WorkerIdSource.parseOrdinal("plain-hostname"))
        assertNull(WorkerIdSource.parseOrdinal("api-server-abc"))
        assertNull(WorkerIdSource.parseOrdinal(""))
        // Digits elsewhere but not at the tail must NOT match.
        assertNull(WorkerIdSource.parseOrdinal("api-3-server"))
        assertNull(WorkerIdSource.parseOrdinal("123-api"))
        assertNull(WorkerIdSource.parseOrdinal("api-3-"))
    }

    @Test
    fun `parseOrdinal returns null when the trailing number overflows Int`() {
        // toIntOrNull returns null for values outside Int range.
        assertNull(WorkerIdSource.parseOrdinal("pod-99999999999999"))
    }

    @Test
    fun `parseOrdinal rejects ordinals that do not fit instead of masking them into a collision`() {
        // Masking would have mapped pod-8 onto pod-0 and pod-17 onto pod-1 under 3 bits.
        assertThrows<IllegalArgumentException> { WorkerIdSource.parseOrdinal("pod-8", bits = 3) }
        assertThrows<IllegalArgumentException> { WorkerIdSource.parseOrdinal("pod-17", bits = 3) }
        // The largest ordinal that fits is returned unchanged.
        assertEquals(7, WorkerIdSource.parseOrdinal("pod-7", bits = 3))
    }

    @Test
    fun `parseOrdinal rejects invalid bits like hash does`() {
        assertThrows<IllegalArgumentException> { WorkerIdSource.parseOrdinal("pod-1", bits = 0) }
        assertThrows<IllegalArgumentException> { WorkerIdSource.parseOrdinal("pod-1", bits = 32) }
    }

    // --- fromEnv -------------------------------------------------------------------------------

    @Test
    fun `fromEnv reads and parses an injected env map`() {
        val env = mapOf("WORKER_ID" to "42", "DC_ID" to "7")
        assertEquals(42, WorkerIdSource.fromEnv("WORKER_ID", env))
        assertEquals(7, WorkerIdSource.fromEnv("DC_ID", env))
    }

    @Test
    fun `fromEnv accepts negative integers (the generator rejects out-of-range downstream)`() {
        // fromEnv's contract is "parse an Int"; range validation happens in the generator.
        // A negative value must pass through — this keeps the helper composable.
        val env = mapOf("WORKER_ID" to "-1")
        assertEquals(-1, WorkerIdSource.fromEnv("WORKER_ID", env))
    }

    @Test
    fun `fromEnv throws a descriptive message when the variable is missing`() {
        val ex = assertThrows<IllegalStateException> {
            WorkerIdSource.fromEnv("UNSET_FOR_TEST", env = emptyMap())
        }
        val msg = ex.message ?: ""
        assertTrue(msg.contains("UNSET_FOR_TEST"), "message must name the missing var: '$msg'")
        assertTrue(
            msg.contains("not set", ignoreCase = true),
            "message must distinguish 'not set' from 'not an Int': '$msg'",
        )
    }

    @Test
    fun `fromEnv throws a descriptive message when the value is not a valid Int`() {
        val env = mapOf("WORKER_ID" to "not-a-number")
        val ex = assertThrows<IllegalStateException> { WorkerIdSource.fromEnv("WORKER_ID", env) }
        val msg = ex.message ?: ""
        assertTrue(msg.contains("WORKER_ID"), "message must name the var: '$msg'")
        assertTrue(
            msg.contains("not a valid", ignoreCase = true) || msg.contains("Int", ignoreCase = true),
            "message must distinguish parse failure from missing: '$msg'",
        )
    }

    @Test
    fun `fromEnv throws on an empty-string value`() {
        // Empty string is set but un-parseable — impl currently treats this as "not an Int".
        val env = mapOf("WORKER_ID" to "")
        assertThrows<IllegalStateException> { WorkerIdSource.fromEnv("WORKER_ID", env) }
    }

    // --- fromHostname / fromNetworkInterface (integration smoke) --------------------------------

    @Test
    fun `fromHostname returns a value inside the bit range`() {
        // Exact value depends on the host running the test; assert range only.
        val v = WorkerIdSource.fromHostname(bits = 10)
        assertTrue(v in 0..1023, "fromHostname out of range: $v")
    }

    @Test
    fun `fromNetworkInterface returns a value in range when a MAC is available, otherwise throws`() {
        // CI containers may or may not have a usable MAC. Accept either outcome and only
        // check that the value (when returned) fits the requested bit width.
        try {
            val v = WorkerIdSource.fromNetworkInterface(bits = 10)
            assertTrue(v in 0..1023, "fromNetworkInterface out of range: $v")
        } catch (e: IllegalStateException) {
            assertTrue(
                (e.message ?: "").contains("network interface", ignoreCase = true),
                "message must describe the missing interface: '${e.message}'",
            )
        }
    }

    // --- default bit width (4.0.0: 5 bits, matching Snowflake) ----------------------------------

    @Test
    fun `default bit width matches the Snowflake worker id field`() {
        assertEquals(5, WorkerIdSource.DEFAULT_BITS)
        val snowflakeMax = io.github.dornol.idkit.flake.SnowflakeIdGenerator(workerId = 0, datacenterId = 0).maxWorkerId
        assertEquals((1 shl WorkerIdSource.DEFAULT_BITS) - 1, snowflakeMax)
    }

    @Test
    fun `hash with default bits always fits a default Snowflake generator`() {
        (0 until 2_000).forEach { i ->
            val workerId = WorkerIdSource.hash("pod-$i")
            assertTrue(workerId in 0..31, "hash('pod-$i') = $workerId must be in 0..31")
            assertEquals(WorkerIdSource.hash("pod-$i", bits = 5), workerId, "default must equal bits = 5")
            // Must construct without IllegalArgumentException.
            io.github.dornol.idkit.flake.SnowflakeIdGenerator(workerId = workerId, datacenterId = 0)
        }
        // Inputs whose 10-bit hash exceeded 31 were exactly the ones that broke before 4.0.0.
        val previouslyRejected = (0 until 2_000).map { "pod-$it" }.first { WorkerIdSource.hash(it, bits = 10) > 31 }
        assertTrue(WorkerIdSource.hash(previouslyRejected) <= 31)
    }

    @Test
    fun `parseOrdinal with default bits accepts 0 to 31 and rejects 32`() {
        assertEquals(0, WorkerIdSource.parseOrdinal("api-0"))
        assertEquals(31, WorkerIdSource.parseOrdinal("api-31"))
        val ex = assertThrows<IllegalArgumentException> { WorkerIdSource.parseOrdinal("api-32") }
        assertTrue(ex.message!!.contains("5 bits"), ex.message)
        // Wider layouts opt in explicitly.
        assertEquals(32, WorkerIdSource.parseOrdinal("api-32", bits = 6))
    }

    @Test
    fun `fromHostname with default bits fits a default Snowflake generator`() {
        val workerId = WorkerIdSource.fromHostname()
        assertTrue(workerId in 0..31, "fromHostname() = $workerId must be in 0..31")
        io.github.dornol.idkit.flake.SnowflakeIdGenerator(workerId = workerId, datacenterId = 0)
    }

    // --- fromPodOrdinal only parses inside Kubernetes ------------------------------------------

    private val inKubernetes = mapOf("KUBERNETES_SERVICE_HOST" to "10.96.0.1")
    private val outsideKubernetes = emptyMap<String, String>()

    @Test
    fun `outside Kubernetes digit-suffixed hostnames are never parsed and return null`() {
        for (host in listOf("ip-10-0-1-245", "build-20261202", "api-3", "web-99999999999999")) {
            assertNull(
                WorkerIdSource.fromPodOrdinal(WorkerIdSource.DEFAULT_BITS, outsideKubernetes) { host },
                "'$host' outside Kubernetes must fall back",
            )
        }
    }

    @Test
    fun `outside Kubernetes the hostname is not even resolved`() {
        val resolutions = java.util.concurrent.atomic.AtomicInteger()
        assertNull(WorkerIdSource.fromPodOrdinal(5, outsideKubernetes) { resolutions.incrementAndGet(); "api-3" })
        assertEquals(0, resolutions.get())
    }

    @Test
    fun `an empty KUBERNETES_SERVICE_HOST counts as outside Kubernetes`() {
        assertNull(WorkerIdSource.fromPodOrdinal(5, mapOf("KUBERNETES_SERVICE_HOST" to "")) { "api-40" })
    }

    @Test
    fun `inside Kubernetes the StatefulSet ordinal is returned`() {
        assertEquals(0, WorkerIdSource.fromPodOrdinal(5, inKubernetes) { "api-0" })
        assertEquals(31, WorkerIdSource.fromPodOrdinal(5, inKubernetes) { "api-31" })
        assertEquals(200, WorkerIdSource.fromPodOrdinal(10, inKubernetes) { "api-200" })
    }

    @Test
    fun `inside Kubernetes a non-StatefulSet hostname returns null`() {
        assertNull(WorkerIdSource.fromPodOrdinal(5, inKubernetes) { "api-7d9f8b6c5-x2k4p" })
        assertNull(WorkerIdSource.fromPodOrdinal(5, inKubernetes) { "standalone" })
    }

    @Test
    fun `inside Kubernetes an ordinal that does not fit fails fast instead of colliding`() {
        val ex = assertThrows<IllegalArgumentException> {
            WorkerIdSource.fromPodOrdinal(5, inKubernetes) { "api-32" }
        }
        assertTrue(ex.message!!.contains("api-32"), ex.message)
    }

    @Test
    fun `the documented fallback chain works on a non-Kubernetes host`() {
        val host = "ip-10-0-1-245"
        val workerId = WorkerIdSource.fromPodOrdinal(5, outsideKubernetes) { host }
            ?: WorkerIdSource.hash(host)
        assertEquals(WorkerIdSource.hash(host), workerId)
        io.github.dornol.idkit.flake.SnowflakeIdGenerator(workerId = workerId, datacenterId = 0)
    }

    @Test
    fun `fromPodOrdinal validates bits before looking at the environment`() {
        assertThrows<IllegalArgumentException> { WorkerIdSource.fromPodOrdinal(0, outsideKubernetes) { "api-1" } }
        assertThrows<IllegalArgumentException> { WorkerIdSource.fromPodOrdinal(32, inKubernetes) { "api-1" } }
    }

    // --- hostname resolution -------------------------------------------------------------------

    @Test
    fun `a non-empty HOSTNAME wins and the local lookup is not even attempted`() {
        val resolved = WorkerIdSource.resolveHostname(mapOf("HOSTNAME" to "api-7")) { error("must not be called") }
        assertEquals("api-7", resolved)
    }

    @Test
    fun `an unset or empty HOSTNAME falls back to the local lookup`() {
        assertEquals("laptop", WorkerIdSource.resolveHostname(emptyMap()) { "laptop" })
        assertEquals("laptop", WorkerIdSource.resolveHostname(mapOf("HOSTNAME" to "")) { "laptop" })
    }

    @Test
    fun `a failing or empty local lookup without HOSTNAME is reported`() {
        for (lookup in listOf<() -> String?>({ throw java.net.UnknownHostException("no dns") }, { null })) {
            val ex = assertThrows<IllegalStateException> { WorkerIdSource.resolveHostname(emptyMap(), lookup) }
            assertEquals("Cannot resolve local hostname", ex.message)
        }
    }

    // --- network interfaces --------------------------------------------------------------------

    private class FakeInterface(
        override val isLoopback: Boolean = false,
        override val isVirtual: Boolean = false,
        private val address: ByteArray? = null,
    ) : WorkerIdSource.NetworkInterfaceView {
        var addressReads = 0
        override val hardwareAddress: ByteArray?
            get() { addressReads++; return address }
    }

    private val mac = byteArrayOf(0x02, 0x42, 0xAC.toByte(), 0x11, 0x00, 0x02)

    @Test
    fun `the MAC is hashed in lowercase colon-separated form`() {
        val id = WorkerIdSource.fromNetworkInterfaces(10, sequenceOf(FakeInterface(address = mac)))
        assertEquals(WorkerIdSource.hash("02:42:ac:11:00:02", 10), id)
    }

    @Test
    fun `loopback, virtual, and address-less interfaces are skipped without reading their address`() {
        val loopback = FakeInterface(isLoopback = true, address = byteArrayOf(1, 1, 1, 1, 1, 1))
        val virtual = FakeInterface(isVirtual = true, address = byteArrayOf(2, 2, 2, 2, 2, 2))
        val noAddress = FakeInterface(address = null)
        val emptyAddress = FakeInterface(address = ByteArray(0))
        val real = FakeInterface(address = mac)
        val later = FakeInterface(address = byteArrayOf(9, 9, 9, 9, 9, 9))

        val id = WorkerIdSource.fromNetworkInterfaces(10, sequenceOf(loopback, virtual, noAddress, emptyAddress, real, later))

        assertEquals(WorkerIdSource.hash("02:42:ac:11:00:02", 10), id, "the first usable interface wins")
        assertEquals(0, loopback.addressReads)
        assertEquals(0, virtual.addressReads)
        assertEquals(0, later.addressReads, "interfaces after the first usable one are not read")
    }

    @Test
    fun `no usable interface is reported`() {
        for (interfaces in listOf(emptySequence(), sequenceOf(FakeInterface(isLoopback = true, address = mac), FakeInterface(address = null)))) {
            val ex = assertThrows<IllegalStateException> { WorkerIdSource.fromNetworkInterfaces(5, interfaces) }
            assertEquals("No non-loopback network interface with a hardware address is available", ex.message)
        }
    }

    @Test
    fun `fromNetworkInterfaces validates bits before reading any interface`() {
        val real = FakeInterface(address = mac)
        assertThrows<IllegalArgumentException> { WorkerIdSource.fromNetworkInterfaces(0, sequenceOf(real)) }
        assertThrows<IllegalArgumentException> { WorkerIdSource.fromNetworkInterfaces(32, sequenceOf(real)) }
        assertEquals(0, real.addressReads)
    }

    @Test
    fun `a MAC-derived id with default bits fits a default Snowflake generator`() {
        val id = WorkerIdSource.fromNetworkInterfaces(WorkerIdSource.DEFAULT_BITS, sequenceOf(FakeInterface(address = mac)))
        assertTrue(id in 0..31)
        io.github.dornol.idkit.flake.SnowflakeIdGenerator(workerId = id, datacenterId = 0)
    }
}
