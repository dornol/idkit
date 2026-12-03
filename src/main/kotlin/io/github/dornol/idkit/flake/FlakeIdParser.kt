package io.github.dornol.idkit.flake

import io.github.dornol.idkit.epochMillisFloor
import java.time.Instant

/**
 * Decomposes a Flake/Snowflake [Long] id back into its `(timestamp, datacenterId, workerId,
 * sequence)` components.
 *
 * The parser must be constructed with the same bit layout, [timestampDivisor], and
 * [epochStart] as the generator that produced the id — otherwise the decomposition will be
 * garbage. Use [of] to build a parser that mirrors an existing [FlakeIdGenerator].
 *
 * Typical uses: correlating ids with log timestamps, attributing ids to the worker that
 * produced them during incident triage, or auditing sequence densities per ms.
 *
 * @since 2.1.0
 */
class FlakeIdParser(
    val timestampBits: Int = 41,
    val datacenterIdBits: Int = 5,
    val workerIdBits: Int = 5,
    val timestampDivisor: Long = 1L,
    val epochStart: Instant = Instant.EPOCH,
) {

    private val sequenceBits: Int
    private val maxSequence: Long
    private val maxWorkerIdL: Long
    private val maxDatacenterIdL: Long
    private val timestampLeftShift: Int
    private val datacenterIdLeftShift: Int
    private val workerIdLeftShift: Int
    private val epochStartMillis: Long = epochStart.toEpochMilli()
    private val maxTimestamp: Long
    private val lowBitsMask: Long

    init {
        validateFlakeLayout(timestampBits, datacenterIdBits, workerIdBits, timestampDivisor)

        val totalBits = UNUSED_BITS + timestampBits + datacenterIdBits + workerIdBits
        sequenceBits = 64 - totalBits
        maxSequence = (1L shl sequenceBits) - 1
        maxWorkerIdL = (1L shl workerIdBits) - 1
        maxDatacenterIdL = (1L shl datacenterIdBits) - 1
        timestampLeftShift = datacenterIdBits + workerIdBits + sequenceBits
        datacenterIdLeftShift = workerIdBits + sequenceBits
        workerIdLeftShift = sequenceBits
        maxTimestamp = (1L shl timestampBits) - 1
        lowBitsMask = (1L shl timestampLeftShift) - 1
    }

    /**
     * Returns the [Instant] at which this id was generated.
     *
     * @throws IllegalArgumentException if the encoded timestamp cannot be represented in epoch
     *   milliseconds for this parser's divisor and epoch (e.g. the id came from a different
     *   layout). Previously this wrapped around silently and returned a bogus instant.
     */
    fun timestampOf(id: Long): Instant {
        val delta = id ushr timestampLeftShift
        val millis = try {
            Math.addExact(Math.multiplyExact(delta, timestampDivisor), epochStartMillis)
        } catch (ex: ArithmeticException) {
            throw IllegalArgumentException(
                "Id $id encodes a timestamp outside the representable range " +
                        "(delta=$delta, divisor=$timestampDivisor, epochStartMillis=$epochStartMillis)",
                ex,
            )
        }
        return Instant.ofEpochMilli(millis)
    }

    /** Returns the datacenter id embedded in this id. */
    fun datacenterOf(id: Long): Int =
        ((id ushr datacenterIdLeftShift) and maxDatacenterIdL).toInt()

    /** Returns the worker id embedded in this id. */
    fun workerOf(id: Long): Int =
        ((id ushr workerIdLeftShift) and maxWorkerIdL).toInt()

    /** Returns the sequence counter value for this id (within its millisecond slice). */
    fun sequenceOf(id: Long): Long = id and maxSequence

    /**
     * Returns the smallest id this layout can produce in the time slice containing [instant]:
     * the slice's timestamp with datacenter, worker, and sequence all zero.
     *
     * Together with [maxIdAt] this turns a time range into a primary-key range, so "rows created
     * between A and B" becomes an index range scan instead of a separate timestamp column:
     *
     * ```sql
     * -- inclusive: every id generated at any instant in [from, to]
     * WHERE id BETWEEN :minIdAt(from) AND :maxIdAt(to)
     * -- half-open: [from, to)
     * WHERE id >= :minIdAt(from) AND id < :minIdAt(to)
     * ```
     *
     * Bounds are **slice-granular**: with `timestampDivisor > 1` every id in the slice that
     * contains [instant] is included, even ones generated slightly before [instant]. Ids are
     * stamped with the generator's internal timestamp, which in tolerant mode can run ahead of the
     * wall clock by up to `clockRegressionTolerance` (borrowed slices, absorbed regressions), so
     * an id generated just before a bound can carry a timestamp just after it.
     *
     * Sub-millisecond precision of [instant] is truncated.
     *
     * @throws IllegalArgumentException if [instant] is before [epochStart] or after the last
     *   instant the timestamp field can represent.
     * @since 4.0.0
     */
    fun minIdAt(instant: Instant): Long = sliceOf(instant) shl timestampLeftShift

    /**
     * Returns the largest id this layout can produce in the time slice containing [instant]:
     * the slice's timestamp with datacenter, worker, and sequence bits all set. See [minIdAt]
     * for how to use the pair and for the granularity caveats.
     *
     * @throws IllegalArgumentException if [instant] is before [epochStart] or after the last
     *   instant the timestamp field can represent.
     * @since 4.0.0
     */
    fun maxIdAt(instant: Instant): Long = minIdAt(instant) or lowBitsMask

    private fun sliceOf(instant: Instant): Long {
        val millis = epochMillisFloor(instant)
        require(millis >= epochStartMillis) {
            "Instant $instant is before this layout's epoch $epochStart"
        }
        // Both operands are non-negative here, so plain division floors. subtractExact cannot
        // overflow once millis >= epochStartMillis unless the epoch itself is very negative.
        val slice = try {
            Math.subtractExact(millis, epochStartMillis) / timestampDivisor
        } catch (ex: ArithmeticException) {
            throw IllegalArgumentException("Instant $instant is too far from epoch $epochStart", ex)
        }
        require(slice <= maxTimestamp) {
            "Instant $instant is beyond the last representable slice of this layout " +
                    "(${timestampBits}-bit timestamp, divisor=$timestampDivisor, epoch=$epochStart)"
        }
        return slice
    }

    /** Decomposes [id] into all four components in a single call. */
    fun decompose(id: Long): FlakeComponents = FlakeComponents(
        timestamp = timestampOf(id),
        datacenterId = datacenterOf(id),
        workerId = workerOf(id),
        sequence = sequenceOf(id),
    )

    companion object {
        /**
         * Constructs a parser that mirrors [generator]'s bit layout, divisor, and epoch.
         * This is the recommended factory when the generator lives in the same process as
         * the parsing code.
         */
        fun of(generator: FlakeIdGenerator): FlakeIdParser = FlakeIdParser(
            timestampBits = generator.timestampBits,
            datacenterIdBits = generator.datacenterIdBits,
            workerIdBits = generator.workerIdBits,
            timestampDivisor = generator.timestampDivisor,
            epochStart = generator.epochStart,
        )
    }
}

/**
 * All four components of a Flake/Snowflake id, produced by [FlakeIdParser.decompose].
 *
 * @since 2.1.0
 */
data class FlakeComponents(
    val timestamp: Instant,
    val datacenterId: Int,
    val workerId: Int,
    val sequence: Long,
)
