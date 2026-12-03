package io.github.dornol.idkit.typeid

import io.github.dornol.idkit.IdParser
import io.github.dornol.idkit.ulid.encodeUlid
import io.github.dornol.idkit.ulid.isValidUlid
import io.github.dornol.idkit.ulid.withDecodedUlid
import io.github.dornol.idkit.uuidv7.UuidV7Parser
import java.time.Instant
import java.util.UUID

/**
 * Encodes, validates, and decodes [TypeIDs](https://github.com/jetify-com/typeid) (spec v0.3):
 * a type prefix, an underscore, and a UUID in 26 lowercase Crockford Base32 characters, such as
 * `user_01h455vb4pex5vsknk084sn02q`.
 *
 *  - The prefix is 0–63 characters of `a-z` and `_`, starting and ending with a letter. With an
 *    empty prefix the TypeID is the bare suffix, without a separator.
 *  - The suffix is the 128 UUID bits in the ULID layout, so its first character is `0`–`7`. It
 *    must be lowercase, and `i`, `l`, `o`, `u` are never valid.
 *  - Because the prefix may itself contain underscores, the suffix follows the *last* underscore.
 *
 * TypeIDs with the same prefix sort lexicographically in UUID v7 generation order.
 *
 * @since 4.0.0
 */
object TypeIdParser : IdParser<String, TypeIdComponents> {

    /** Longest prefix the TypeID spec allows. */
    const val MAX_PREFIX_LENGTH: Int = 63

    private const val SUFFIX_LENGTH = 26

    /**
     * Returns the TypeID for [prefix] and [uuid].
     *
     * @throws IllegalArgumentException if [prefix] is not a valid TypeID prefix.
     */
    @JvmStatic
    fun encode(prefix: String, uuid: UUID): String {
        requireValidPrefix(prefix)
        val suffix = encodeSuffix(uuid)
        return if (prefix.isEmpty()) suffix else "${prefix}_$suffix"
    }

    /** Returns `true` if [prefix] may be used as a TypeID prefix (the empty prefix included). */
    @JvmStatic
    fun isValidPrefix(prefix: String): Boolean {
        if (prefix.isEmpty()) return true
        if (prefix.length > MAX_PREFIX_LENGTH) return false
        if (prefix.first() !in 'a'..'z' || prefix.last() !in 'a'..'z') return false
        return prefix.all { it in 'a'..'z' || it == '_' }
    }

    /** Returns `true` if [value] is a valid TypeID. Never throws. */
    override fun isValid(value: String): Boolean {
        val separator = value.lastIndexOf('_')
        val prefix = if (separator < 0) "" else value.substring(0, separator)
        if (separator == 0 || !isValidPrefix(prefix)) return false
        return isValidSuffix(value.substring(separator + 1))
    }

    /**
     * Splits [value] into its prefix and UUID.
     *
     * @throws IllegalArgumentException if [value] is not a valid TypeID.
     */
    override fun decompose(value: String): TypeIdComponents {
        val separator = value.lastIndexOf('_')
        require(separator != 0) { "Invalid TypeID '$value': a separator requires a non-empty prefix" }
        val prefix = if (separator < 0) "" else value.substring(0, separator)
        require(isValidPrefix(prefix)) { "Invalid TypeID '$value': malformed prefix '$prefix'" }
        val suffix = value.substring(separator + 1)
        require(isValidSuffix(suffix)) { "Invalid TypeID '$value': malformed suffix '$suffix'" }
        return TypeIdComponents(prefix, decodeSuffix(suffix))
    }

    /** Returns the prefix of [typeId] (empty when it has none). */
    @JvmStatic
    fun prefixOf(typeId: String): String = decompose(typeId).prefix

    /** Returns the UUID encoded in [typeId]. */
    @JvmStatic
    fun uuidOf(typeId: String): UUID = decompose(typeId).uuid

    /**
     * Returns the timestamp of the UUID v7 encoded in [typeId].
     *
     * @throws IllegalArgumentException if [typeId] is invalid or does not encode a UUID v7.
     */
    @JvmStatic
    fun timestampOf(typeId: String): Instant = UuidV7Parser.timestampOf(uuidOf(typeId))

    /**
     * Returns the smallest UUID v7 TypeID with [prefix] for the millisecond containing [instant].
     * With [maxIdAt] it turns a time range into a key range over a column of TypeIDs sharing one
     * prefix (`id >= minIdAt(p, from) AND id < minIdAt(p, to)`), under a binary / `C` collation.
     *
     * @throws IllegalArgumentException if [prefix] is invalid or [instant] is outside the 48-bit
     *   timestamp range.
     */
    @JvmStatic
    fun minIdAt(prefix: String, instant: Instant): String = encode(prefix, UuidV7Parser.minIdAt(instant))

    /**
     * Returns the largest UUID v7 TypeID with [prefix] for the millisecond containing [instant].
     * See [minIdAt].
     */
    @JvmStatic
    fun maxIdAt(prefix: String, instant: Instant): String = encode(prefix, UuidV7Parser.maxIdAt(instant))

    internal fun requireValidPrefix(prefix: String) {
        require(isValidPrefix(prefix)) {
            "Invalid TypeID prefix '$prefix': use at most $MAX_PREFIX_LENGTH characters of a-z and '_', " +
                    "starting and ending with a letter"
        }
    }

    internal fun encodeSuffix(uuid: UUID): String {
        val msb = uuid.mostSignificantBits
        // The ULID encoder emits uppercase Crockford Base32; TypeID uses the lowercase form.
        return encodeUlid(msb ushr 16, msb and 0xFFFFL, uuid.leastSignificantBits).lowercase()
    }

    private fun isValidSuffix(suffix: String): Boolean =
        suffix.length == SUFFIX_LENGTH && suffix.none { it in 'A'..'Z' } && isValidUlid(suffix)

    private fun decodeSuffix(suffix: String): UUID = withDecodedUlid(suffix) { ts, hi, lo ->
        UUID((ts shl 16) or hi, lo)
    }
}
