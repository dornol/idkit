package io.github.dornol.idkit.uuidv7

import io.github.dornol.idkit.IdParser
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

    private fun requireValid(uuid: UUID) {
        require(isValid(uuid)) {
            "Not a valid UUID v7: version=${uuid.version()}, variant=${uuid.variant()}"
        }
    }

    private const val COUNTER_MASK = 0xFFFL
    private const val RANDOM_BITS_MASK = 0x3FFFFFFFFFFFFFFFL
}
