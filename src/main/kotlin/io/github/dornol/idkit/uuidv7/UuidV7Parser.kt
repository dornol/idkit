package io.github.dornol.idkit.uuidv7

import io.github.dornol.idkit.IdParser
import io.github.dornol.idkit.epochMillisFloor
import java.time.Instant
import java.util.UUID

/**
 * Utilities for inspecting UUID v7 values.
 *
 * @since 2.1.0
 */
object UuidV7Parser : IdParser<UUID, UuidV7Components> {

    /**
     * Returns the [Instant] embedded in the first 48 bits of [uuid]'s `mostSigBits`.
     *
     * @throws IllegalArgumentException if [uuid] is not a version 7 UUID. This is a strict
     *   check; if you intend to accept other UUID versions, use [rawTimestampOf] instead.
     */
    @JvmStatic
    fun timestampOf(uuid: UUID): Instant {
        require(uuid.version() == 7) {
            "Not a UUID v7: version=${uuid.version()}"
        }
        return Instant.ofEpochMilli(rawTimestampOf(uuid))
    }

    /**
     * Returns the top 48 bits of [uuid]'s `mostSigBits`, without validating the version
     * field. Intended for interop scenarios where the stream carries UUIDs produced against
     * older or non-standard time-ordered profiles (pre-RFC-9562 v7 drafts, UUID v6, or
     * custom time-ordered UUIDs) whose timestamp layout matches v7 but whose version field
     * does not. Use [timestampOf] for strict v7 input.
     */
    @JvmStatic
    fun rawTimestampOf(uuid: UUID): Long = uuid.mostSignificantBits ushr 16

    /**
     * Returns `true` iff [uuid] has `version() == 7`. Cheap guard mirror of
     * [io.github.dornol.idkit.ulid.UlidParser.isValid] for call sites that want a boolean check
     * instead of `require()`-based validation.
     *
     * @since 2.3.0
     */
    override fun isValid(value: UUID): Boolean = value.version() == 7 && value.variant() == 2

    /**
     * Returns `true` iff [text] is a canonical 36-character UUID string (`8-4-4-4-12` hex
     * digits, either case) whose version is 7 and variant is RFC 9562.
     * Does not throw; returns `false` on malformed input.
     *
     * [UUID.fromString] alone is not used as the format check because it accepts
     * non-canonical forms such as `0-0-7000-8000-0` or signed segments.
     *
     * @since 2.3.0
     */
    @JvmStatic
    fun isValid(text: CharSequence): Boolean {
        if (!isCanonicalUuidText(text)) return false
        val parsed = try {
            UUID.fromString(text.toString())
        } catch (_: IllegalArgumentException) {
            return false
        }
        return isValid(parsed)
    }

    private fun isCanonicalUuidText(text: CharSequence): Boolean {
        if (text.length != 36) return false
        for (i in 0 until 36) {
            val c = text[i]
            val ok = if (i == 8 || i == 13 || i == 18 || i == 23) {
                c == '-'
            } else {
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            }
            if (!ok) return false
        }
        return true
    }

    /** Returns the 12-bit dedicated monotonic counter from `rand_a`. */
    @JvmStatic
    fun counterOf(uuid: UUID): Long {
        requireValid(uuid)
        return uuid.mostSignificantBits and COUNTER_MASK
    }

    /** Returns the 62-bit `rand_b` value as a non-negative Long. */
    @JvmStatic
    fun randomBitsOf(uuid: UUID): Long {
        requireValid(uuid)
        return uuid.leastSignificantBits and RANDOM_BITS_MASK
    }

    /** Decodes all UUID v7 fields used by idkit in one call. */
    override fun decompose(value: UUID): UuidV7Components = UuidV7Components(
        timestamp = timestampOf(value),
        counter = counterOf(value),
        randomBits = randomBitsOf(value),
    )

    /**
     * Returns the smallest UUID v7 for the millisecond containing [instant]: its timestamp, the
     * version and variant bits, and every other bit zero.
     *
     * Together with [maxIdAt] this turns a time range into a key range over a UUID v7 column:
     * `WHERE id BETWEEN :minIdAt(from) AND :maxIdAt(to)` (inclusive) or
     * `id >= :minIdAt(from) AND id < :minIdAt(to)` (half-open). The bounds assume the column
     * orders UUIDs by their 16 bytes, as PostgreSQL `uuid` and `BINARY(16)` columns do. SQL
     * Server's `uniqueidentifier` uses a different byte order, so store v7 ids there as
     * `BINARY(16)` for range queries. [UUID.compareTo] agrees with byte order for v7 values
     * until the year 6429, when the timestamp's top bit flips the signed comparison.
     *
     * The generator keeps the last timestamp when the clock moves backwards, so an id can carry
     * a timestamp slightly later than the instant it was generated at.
     *
     * Sub-millisecond precision of [instant] is truncated.
     *
     * @throws IllegalArgumentException if [instant] is before the Unix epoch or after the last
     *   millisecond a 48-bit timestamp can represent (year 10889).
     * @since 4.0.0
     */
    @JvmStatic
    fun minIdAt(instant: Instant): UUID =
        UUID((timestampField(instant) shl 16) or VERSION_7_BITS, VARIANT_BITS)

    /**
     * Returns the largest UUID v7 for the millisecond containing [instant]: its timestamp, the
     * version and variant bits, and every other bit set. See [minIdAt] for usage and caveats.
     *
     * @throws IllegalArgumentException if [instant] is outside the 48-bit timestamp range.
     * @since 4.0.0
     */
    @JvmStatic
    fun maxIdAt(instant: Instant): UUID =
        UUID((timestampField(instant) shl 16) or VERSION_7_BITS or COUNTER_MASK, VARIANT_BITS or RANDOM_BITS_MASK)

    private fun timestampField(instant: Instant): Long {
        val millis = epochMillisFloor(instant)
        require(millis in 0..MAX_TIMESTAMP) {
            "Instant $instant is outside the 48-bit UUID v7 timestamp range"
        }
        return millis
    }

    private fun requireValid(uuid: UUID) {
        require(isValid(uuid)) {
            "Not a valid UUID v7: version=${uuid.version()}, variant=${uuid.variant()}"
        }
    }

    private const val COUNTER_MASK = 0xFFFL
    private const val RANDOM_BITS_MASK = 0x3FFFFFFFFFFFFFFFL
    private const val VERSION_7_BITS = 0x7000L
    private const val VARIANT_BITS = Long.MIN_VALUE // 0b10 in the top two bits of lsb
    private const val MAX_TIMESTAMP = (1L shl 48) - 1
}
