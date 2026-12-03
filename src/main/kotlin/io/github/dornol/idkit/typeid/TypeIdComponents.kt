package io.github.dornol.idkit.typeid

import java.util.UUID

/**
 * Decoded parts of a TypeID: its type [prefix] (empty when the TypeID has none) and the [uuid]
 * its 26-character suffix encodes.
 *
 * @since 4.0.0
 */
data class TypeIdComponents(
    val prefix: String,
    val uuid: UUID,
)
