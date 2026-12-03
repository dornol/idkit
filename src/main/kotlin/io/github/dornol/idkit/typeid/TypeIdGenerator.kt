package io.github.dornol.idkit.typeid

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import java.util.UUID

/**
 * Generates [TypeIDs](https://github.com/jetify-com/typeid) such as
 * `user_01h455vb4pex5vsknk084sn02q`: the [prefix] names the entity type, and the suffix encodes a
 * UUID from [uuidGenerator] (UUID v7 by default, so ids with one prefix sort by creation time).
 *
 * Thread safety and monotonicity are those of [uuidGenerator]. Decode the result with
 * [TypeIdParser].
 *
 * @param prefix the type prefix: 0–63 characters of `a-z` and `_`, starting and ending with a
 *   letter. An empty prefix produces bare 26-character suffixes.
 * @param uuidGenerator the source of the encoded UUIDs.
 * @throws IllegalArgumentException if [prefix] is not a valid TypeID prefix.
 * @since 4.0.0
 */
class TypeIdGenerator @JvmOverloads constructor(
    val prefix: String,
    private val uuidGenerator: IdGenerator<UUID> = UuidV7IdGenerator(),
) : IdGenerator<String> {

    init {
        TypeIdParser.requireValidPrefix(prefix)
    }

    private val head = if (prefix.isEmpty()) "" else "${prefix}_"

    override fun nextId(): String = head + TypeIdParser.encodeSuffix(uuidGenerator.nextId())

    /** Delegates the batch to [uuidGenerator], so its batching (if any) applies. */
    override fun nextIds(count: Int): List<String> =
        uuidGenerator.nextIds(count).map { head + TypeIdParser.encodeSuffix(it) }
}
