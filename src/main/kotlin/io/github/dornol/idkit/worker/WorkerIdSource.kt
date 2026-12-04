package io.github.dornol.idkit.worker

import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Helpers for deriving a `workerId` (and optionally a `datacenterId`) from runtime context,
 * so that each node in a distributed deployment gets a distinct id without hand-rolled
 * coordination.
 *
 * The core functions are pure — [hash] and [parseOrdinal] take a string and a bit width and
 * return an id. The remaining entry points read from the environment ([fromHostname],
 * [fromPodOrdinal], [fromEnv], [fromNetworkInterface]) and delegate to the pure helpers, so
 * tests can exercise the same logic deterministically by passing hostnames/env maps directly.
 *
 * All returned values are in `[0, 2^bits)` and safely fit a [FlakeIdGenerator] / Snowflake
 * `workerId: Int` parameter. `bits` defaults to [DEFAULT_BITS] (5), the worker-id width of
 * [io.github.dornol.idkit.flake.SnowflakeIdGenerator], so default results can be passed to a
 * Snowflake generator directly. Pass the generator's `workerIdBits` for custom Flake layouts.
 *
 * **Hash-based ids collide.** [hash], [fromHostname], and [fromNetworkInterface] map arbitrary
 * names onto `2^bits` values, so distinct hosts can share a worker id and then emit duplicate
 * ids. With the default 5 bits (32 values) the chance of at least one collision passes 50% at
 * about 7 hosts (birthday bound). Use them only for very small fleets or local development;
 * prefer unique sources — a distributed lease ([WorkerIdLease]), [fromPodOrdinal], or an
 * explicitly assigned [fromEnv] value — for anything larger.
 *
 * @since 2.2.0
 */
object WorkerIdSource {

    /**
     * Default bit width for every helper: 5 bits (`0..31`), matching the worker-id field of
     * [io.github.dornol.idkit.flake.SnowflakeIdGenerator]. Was 10 before 4.0.0, which produced
     * values a default Snowflake generator rejected.
     *
     * @since 4.0.0
     */
    const val DEFAULT_BITS: Int = 5

    /**
     * Maps [value] deterministically to `[0, 2^bits)` using [String.hashCode] masked to [bits].
     * Stable across JVM restarts (the JLS specifies `String.hashCode`).
     *
     * Not unique: different values can map to the same id (see the collision note on
     * [WorkerIdSource]). Changing [bits] also changes the result for the same value.
     */
    fun hash(value: String, bits: Int = DEFAULT_BITS): Int {
        require(bits in 1..31) { "bits must be between 1 and 31, was $bits" }
        return value.hashCode() and ((1 shl bits) - 1)
    }

    /**
     * Parses the trailing ordinal of a Kubernetes StatefulSet pod hostname
     * (e.g. `"api-server-3"` → `3`). Returns `null` if [hostname] does not end with
     * `-<digits>`, letting the caller fall back to another strategy.
     *
     * Ordinals are unique per StatefulSet, so they are returned unchanged rather than masked:
     * masking would silently map e.g. pod 32 onto pod 0 under `bits = 5` and make two pods
     * emit ids with the same worker id.
     *
     * @throws IllegalArgumentException if the ordinal does not fit in [bits] (scale the
     *   StatefulSet down or widen the worker-id field).
     */
    fun parseOrdinal(hostname: String, bits: Int = DEFAULT_BITS): Int? {
        require(bits in 1..31) { "bits must be between 1 and 31, was $bits" }
        val match = ORDINAL_SUFFIX.find(hostname) ?: return null
        val ordinal = match.groupValues[1].toIntOrNull() ?: return null
        val max = (1 shl bits) - 1
        require(ordinal <= max) {
            "StatefulSet ordinal $ordinal of '$hostname' does not fit in $bits bits (max $max); " +
                    "masking it would collide with another pod's worker id"
        }
        return ordinal
    }

    /**
     * Convenience: [hash] of the local hostname.
     *
     * The hostname is resolved by reading the `HOSTNAME` environment variable first (if set
     * and non-empty), then falling back to [InetAddress.getLocalHost]'s `hostName`. The
     * env-first order favors container / Kubernetes environments where the orchestrator sets
     * `HOSTNAME` reliably; on local dev machines the variable may be inherited from a parent
     * shell and take precedence over the real host name — that is expected.
     */
    fun fromHostname(bits: Int = DEFAULT_BITS): Int = hash(localHostname(), bits)

    /**
     * Convenience: the StatefulSet ordinal of the local pod, via [parseOrdinal] on the local
     * hostname.
     *
     * Returns `null` — so callers can fall back, e.g. `fromPodOrdinal() ?: fromEnv()` — when:
     *  - the process is **not running in Kubernetes** (no `KUBERNETES_SERVICE_HOST` env var).
     *    Outside a pod there is no pod ordinal, and hostnames such as EC2's `ip-10-0-1-245` or
     *    `build-20261202` merely happen to end in digits; they are never parsed.
     *  - the hostname does not end with `-<digits>`.
     *
     * Inside Kubernetes an ordinal that does not fit in [bits] still throws: silently falling
     * back would hand two pods the same worker id.
     *
     * Uses the same hostname-resolution order as [fromHostname].
     *
     * @throws IllegalArgumentException inside Kubernetes when the ordinal does not fit in [bits].
     */
    fun fromPodOrdinal(bits: Int = DEFAULT_BITS): Int? =
        fromPodOrdinal(bits, System.getenv()) { localHostname() }

    /** Testable core of [fromPodOrdinal]; [hostname] is only resolved inside Kubernetes. */
    internal fun fromPodOrdinal(bits: Int, env: Map<String, String>, hostname: () -> String): Int? {
        require(bits in 1..31) { "bits must be between 1 and 31, was $bits" }
        if (env[KUBERNETES_ENV].isNullOrEmpty()) return null
        return parseOrdinal(hostname(), bits)
    }

    /** Injected into every Kubernetes pod regardless of `enableServiceLinks`. */
    private const val KUBERNETES_ENV = "KUBERNETES_SERVICE_HOST"

    /**
     * Reads [name] from [env] and parses it as an `Int`.
     *
     * @param env defaults to the live process environment; tests can pass a stubbed map.
     * @throws IllegalStateException if the variable is unset or not a valid integer.
     */
    fun fromEnv(name: String = "WORKER_ID", env: Map<String, String> = System.getenv()): Int {
        val raw = env[name] ?: error("Env var '$name' is not set")
        return raw.toIntOrNull() ?: error("Env var '$name'='$raw' is not a valid Int")
    }

    /**
     * Derives a worker id from the MAC address of the first non-loopback, non-virtual
     * network interface.
     *
     * @throws IllegalStateException when no such interface is available (common in some
     *   container runtimes — prefer [fromPodOrdinal] or [fromEnv] in that case).
     */
    fun fromNetworkInterface(bits: Int = DEFAULT_BITS): Int =
        fromNetworkInterfaces(bits, systemNetworkInterfaces())

    /** Testable core of [fromNetworkInterface]: picks the first usable MAC from [interfaces]. */
    internal fun fromNetworkInterfaces(bits: Int, interfaces: Sequence<NetworkInterfaceView>): Int {
        require(bits in 1..31) { "bits must be between 1 and 31, was $bits" }
        val mac = interfaces
            .filter { !it.isLoopback && !it.isVirtual }
            .mapNotNull { it.hardwareAddress?.takeIf { address -> address.isNotEmpty() } }
            .firstOrNull()
            ?: error("No non-loopback network interface with a hardware address is available")
        // Delegate to `hash` so the JLS-specified stability of `String.hashCode` carries
        // over to the MAC-derived id too. Colon-separated lowercase hex is the common MAC
        // representation and hashes identically across JVM versions.
        val mac48 = mac.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
        return hash(mac48, bits)
    }

    /** The parts of a [NetworkInterface] that [fromNetworkInterface] looks at. */
    internal interface NetworkInterfaceView {
        val isLoopback: Boolean
        val isVirtual: Boolean
        val hardwareAddress: ByteArray?
    }

    /** Live interfaces, read lazily so a skipped interface's address is never queried. */
    private fun systemNetworkInterfaces(): Sequence<NetworkInterfaceView> =
        (NetworkInterface.getNetworkInterfaces()?.asSequence() ?: emptySequence()).map { iface ->
            object : NetworkInterfaceView {
                override val isLoopback: Boolean get() = iface.isLoopback
                override val isVirtual: Boolean get() = iface.isVirtual
                override val hardwareAddress: ByteArray? get() = iface.hardwareAddress
            }
        }

    private val ORDINAL_SUFFIX = Regex("-(\\d+)$")

    private fun localHostname(): String =
        resolveHostname(System.getenv()) { InetAddress.getLocalHost().hostName }

    /**
     * Testable core of the hostname lookup: a non-empty `HOSTNAME` in [env] wins, then
     * [localHost]; a failing lookup is an error.
     */
    internal fun resolveHostname(env: Map<String, String>, localHost: () -> String?): String {
        env["HOSTNAME"]?.takeIf { it.isNotEmpty() }?.let { return it }
        return runCatching(localHost).getOrNull() ?: error("Cannot resolve local hostname")
    }
}
