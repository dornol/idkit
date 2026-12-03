package io.github.dornol.idkit.ulid

import io.github.dornol.idkit.epochMillisFloor
import java.time.Instant
import java.util.UUID

/**
 * Utilities for inspecting and converting ULID strings.
 *
 * All operations are stateless; the singleton [object] form is appropriate here.
 *
 * @since 2.1.0
 */
object UlidParser {

    /**
     * Returns the [Instant] embedded in the first 10 characters of [ulid].
     *
     * @throws IllegalArgumentException if [ulid] is malformed.
     */
    fun timestampOf(ulid: String): Instant =
        Instant.ofEpochMilli(decodeTimestamp(ulid))

    /**
     * Converts [ulid] into its canonical 16-byte binary representation (big-endian):
     *  - bytes 0..5  — 48-bit timestamp
     *  - bytes 6..15 — 80-bit randomness
     *
     * @throws IllegalArgumentException if [ulid] is malformed.
     */
    fun toBytes(ulid: String): ByteArray = withDecodedUlid(ulid) { ts, hi, lo ->
        packToBytes(ts, hi, lo)
    }

    /**
     * Encodes the 16-byte binary form of a ULID back into its 26-char string form.
     *
     * @throws IllegalArgumentException if [bytes] is not exactly 16 bytes.
     */
    fun fromBytes(bytes: ByteArray): String {
        require(bytes.size == 16) { "ULID binary form must be 16 bytes, got ${bytes.size}" }
        val ts = ((bytes[0].toLong() and 0xFFL) shl 40) or
                ((bytes[1].toLong() and 0xFFL) shl 32) or
                ((bytes[2].toLong() and 0xFFL) shl 24) or
                ((bytes[3].toLong() and 0xFFL) shl 16) or
                ((bytes[4].toLong() and 0xFFL) shl 8) or
                (bytes[5].toLong() and 0xFFL)
        val randomHi = ((bytes[6].toLong() and 0xFFL) shl 8) or
                (bytes[7].toLong() and 0xFFL)
        var randomLo = 0L
        for (i in 8..15) {
            randomLo = (randomLo shl 8) or (bytes[i].toLong() and 0xFFL)
        }
        return encodeUlid(ts, randomHi, randomLo)
    }

    /**
     * Converts [ulid] into a [UUID] carrying the same 128 bits: the 48-bit timestamp in the top of
     * [UUID.getMostSignificantBits], followed by the 80-bit randomness. Use it to store ULIDs in a
     * native `uuid` column such as PostgreSQL `uuid`.
     *
     * The conversion is lossless and [fromUuid] reverses it, but the result is a 128-bit
     * container, not an RFC 9562 UUID: its version and variant bits hold ULID randomness.
     *
     * Ordering: PostgreSQL compares `uuid` values as unsigned bytes, so a `uuid` column keeps ULID
     * generation order, and the bounds from [minIdAt] / [maxIdAt] can be converted with this
     * function for range queries. [UUID.compareTo] compares *signed* longs and SQL Server orders
     * `uniqueidentifier` by a different byte grouping, so neither preserves ULID order.
     *
     * @throws IllegalArgumentException if [ulid] is malformed.
     * @since 4.0.0
     */
    @JvmStatic
    fun toUuid(ulid: String): UUID = withDecodedUlid(ulid) { ts, hi, lo ->
        UUID((ts shl 16) or hi, lo)
    }

    /**
     * Encodes the 128 bits of [uuid] as a ULID string; the inverse of [toUuid].
     *
     * Every [UUID] maps to a valid ULID. For a UUID v7 the ULID timestamp equals the UUID's
     * embedded Unix-millisecond timestamp, since both formats start with the same 48-bit field.
     *
     * @since 4.0.0
     */
    @JvmStatic
    fun fromUuid(uuid: UUID): String =
        encodeUlid(uuid.mostSignificantBits ushr 16, uuid.mostSignificantBits and 0xFFFFL, uuid.leastSignificantBits)

    /**
     * Returns `true` if [ulid] is a syntactically valid ULID string — 26 characters, all from
     * the Crockford Base32 alphabet (either case, per the ULID spec), and with a timestamp that
     * fits in 48 bits.
     *
     * Never throws; intended as a cheap pre-check.
     */
    fun isValid(ulid: String): Boolean = isValidUlid(ulid)

    /**
     * Returns the canonical uppercase form of [ulid].
     *
     * Decoding accepts either case, so `01hzx...` and `01HZX...` denote the same ULID. Store and
     * compare the canonical form: otherwise case variants become distinct keys, and lowercase
     * strings sort after every uppercase one, breaking the ordering ULIDs are chosen for.
     *
     * @throws IllegalArgumentException if [ulid] is not a valid ULID.
     * @since 4.0.0
     */
    fun canonicalize(ulid: String): String {
        require(isValidUlid(ulid)) { "Invalid ULID: '$ulid'" }
        // Validation guarantees ASCII Crockford characters, so this is locale-independent.
        return ulid.uppercase()
    }

    /**
     * Returns the smallest ULID for the millisecond containing [instant]: its timestamp followed
     * by 80 zero bits (`<timestamp>0000000000000000`).
     *
     * Together with [maxIdAt] this turns a time range into a key range over a ULID column:
     * `WHERE id BETWEEN :minIdAt(from) AND :maxIdAt(to)` (inclusive) or
     * `id >= :minIdAt(from) AND id < :minIdAt(to)` (half-open). The bounds rely on ULIDs sorting
     * lexicographically, so the column must hold the canonical uppercase form (see
     * [canonicalize]) under a binary / `C` collation; a case-insensitive or locale-aware
     * collation can reorder them. For the 16-byte form, compare against [toBytes] of the bounds.
     *
     * The generator keeps the last timestamp when the clock moves backwards, so a ULID can carry
     * a timestamp slightly later than the instant it was generated at.
     *
     * Sub-millisecond precision of [instant] is truncated.
     *
     * @throws IllegalArgumentException if [instant] is before the Unix epoch or after the last
     *   millisecond a 48-bit ULID timestamp can represent (year 10889).
     * @since 4.0.0
     */
    @JvmStatic
    fun minIdAt(instant: Instant): String = encodeUlid(ulidTimestampOf(instant), 0L, 0L)

    /**
     * Returns the largest ULID for the millisecond containing [instant]: its timestamp followed
     * by 80 one bits (`<timestamp>ZZZZZZZZZZZZZZZZ`). See [minIdAt] for usage and caveats.
     *
     * @throws IllegalArgumentException if [instant] is outside the 48-bit ULID timestamp range.
     * @since 4.0.0
     */
    @JvmStatic
    fun maxIdAt(instant: Instant): String = encodeUlid(ulidTimestampOf(instant), 0xFFFFL, -1L)

    private fun ulidTimestampOf(instant: Instant): Long {
        val millis = epochMillisFloor(instant)
        require(millis in 0..MAX_ULID_TIMESTAMP) {
            "Instant $instant is outside the 48-bit ULID timestamp range"
        }
        return millis
    }

    private const val MAX_ULID_TIMESTAMP: Long = (1L shl 48) - 1

    private fun packToBytes(ts: Long, randomHi: Long, randomLo: Long): ByteArray {
        val bytes = ByteArray(16)
        bytes[0] = (ts ushr 40).toByte()
        bytes[1] = (ts ushr 32).toByte()
        bytes[2] = (ts ushr 24).toByte()
        bytes[3] = (ts ushr 16).toByte()
        bytes[4] = (ts ushr 8).toByte()
        bytes[5] = ts.toByte()
        bytes[6] = (randomHi ushr 8).toByte()
        bytes[7] = randomHi.toByte()
        for (i in 0..7) {
            bytes[8 + i] = (randomLo ushr ((7 - i) * 8)).toByte()
        }
        return bytes
    }
}
