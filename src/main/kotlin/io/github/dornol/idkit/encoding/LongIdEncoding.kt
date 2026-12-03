package io.github.dornol.idkit.encoding

private const val ASCII_SIZE = 128

/**
 * Fixed-width text encodings for `Long` ids, for short public identifiers such as URL path
 * segments: `LongIdEncoding.BASE62.encode(1849239127311806464L)` returns an 11-character string
 * and [decode] restores the exact value.
 *
 * The 64 bits are encoded as an **unsigned** number, so every `Long` round-trips, negative values
 * included. The output always has [length] characters (left-padded with the zero digit) and the
 * alphabet is in ASCII order, so for non-negative ids — every Flake and Snowflake id — the
 * encoded strings sort lexicographically in numeric order. Negative values sort after positive
 * ones (unsigned order).
 *
 * This is an encoding, not encryption: anyone can decode the value, and a Flake id's timestamp
 * stays recoverable.
 *
 * @since 4.0.0
 */
enum class LongIdEncoding(
    /** Number of characters in every encoded value. */
    val length: Int,
    private val alphabet: String,
    private val caseInsensitive: Boolean,
) {
    /**
     * 11 characters of `0-9A-Za-z`. Case-sensitive, so lexicographic order holds only under a
     * binary (case-sensitive) collation.
     */
    BASE62(11, "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz", caseInsensitive = false),

    /**
     * 13 characters of Crockford Base32 (`0-9` and `A-Z` without `I`, `L`, `O`, `U`), the ULID
     * alphabet. Encodes uppercase and decodes either case, so it survives case-insensitive systems.
     */
    CROCKFORD_BASE32(13, "0123456789ABCDEFGHJKMNPQRSTVWXYZ", caseInsensitive = true),
    ;

    private val radix: ULong = alphabet.length.toULong()

    private val digits: IntArray = IntArray(ASCII_SIZE) { -1 }.also { table ->
        alphabet.forEachIndexed { index, char ->
            table[char.code] = index
            if (caseInsensitive) table[char.lowercaseChar().code] = index
        }
    }

    /** Encoding of `-1L` (2^64 - 1): the largest value [length] characters may hold. */
    private val maxEncoded: String = encode(-1L)

    /** Returns [id] as exactly [length] characters. */
    fun encode(id: Long): String {
        val chars = CharArray(length)
        var remaining = id.toULong()
        for (index in length - 1 downTo 0) {
            chars[index] = alphabet[(remaining % radix).toInt()]
            remaining /= radix
        }
        return String(chars)
    }

    /**
     * Returns the `Long` that [text] encodes.
     *
     * @throws IllegalArgumentException if [text] is not a valid encoding (see [isValid]).
     */
    fun decode(text: CharSequence): Long {
        require(isValid(text)) {
            "Invalid $name id '$text': expected $length characters of the $name alphabet, at most '$maxEncoded'"
        }
        var value = 0UL
        for (char in text) value = value * radix + digits[char.code].toULong()
        return value.toLong()
    }

    /**
     * Returns `true` if [text] has exactly [length] characters of this alphabet and does not
     * exceed 64 bits. Never throws.
     */
    fun isValid(text: CharSequence): Boolean {
        if (text.length != length) return false
        for (char in text) {
            if (char.code >= ASCII_SIZE || digits[char.code] < 0) return false
        }
        // Fixed width: the first differing digit decides whether the value overflows 64 bits.
        for (index in 0 until length) {
            val digit = digits[text[index].code]
            val max = digits[maxEncoded[index].code]
            if (digit != max) return digit < max
        }
        return true
    }
}
