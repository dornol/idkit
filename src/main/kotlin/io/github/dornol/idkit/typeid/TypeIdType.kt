package io.github.dornol.idkit.typeid

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import java.util.UUID
import java.util.function.Function

/**
 * Binds a TypeID [prefix] to a wrapper type [T], so each entity gets its own id type: a `UserId`
 * cannot be passed where an `OrderId` is expected, and parsing checks the prefix.
 *
 * ```kotlin
 * @JvmInline value class UserId(val value: String)
 *
 * object UserIds : TypeIdType<UserId>("user", ::UserId)
 *
 * val id: UserId = UserIds.nextId()              // UserId(value=user_01h455vb4pex5vsknk084sn02q)
 * val parsed: UserId = UserIds.parse(input)      // rejects "order_..." and malformed TypeIDs
 * ```
 *
 * From Java, use a record: `new TypeIdType<>("user", UserId::new)`. [factory] receives the
 * canonical TypeID string; recover the UUID with [TypeIdParser.uuidOf].
 *
 * @param prefix the TypeID prefix of every id of this type; may be empty.
 * @param factory wraps a TypeID string in [T]; must be thread-safe.
 * @param uuidGenerator the UUID source, UUID v7 by default.
 * @throws IllegalArgumentException if [prefix] is not a valid TypeID prefix.
 * @since 4.0.0
 */
open class TypeIdType<T> @JvmOverloads constructor(
    val prefix: String,
    private val factory: Function<String, T>,
    uuidGenerator: IdGenerator<UUID> = UuidV7IdGenerator(),
) : IdGenerator<T> {

    private val generator = TypeIdGenerator(prefix, uuidGenerator)

    override fun nextId(): T = factory.apply(generator.nextId())

    /** Delegates the batch to the UUID generator, so its batching (if any) applies. */
    override fun nextIds(count: Int): List<T> = generator.nextIds(count).map(factory::apply)

    /** Returns `true` if [typeId] is a valid TypeID with this type's [prefix]. Never throws. */
    fun isValid(typeId: String): Boolean =
        TypeIdParser.isValid(typeId) && TypeIdParser.prefixOf(typeId) == prefix

    /**
     * Wraps [typeId] in [T] after checking that it is a valid TypeID with this type's [prefix].
     *
     * @throws IllegalArgumentException if [typeId] is malformed or has another prefix.
     */
    fun parse(typeId: String): T {
        val actual = TypeIdParser.prefixOf(typeId)
        require(actual == prefix) { "Expected a TypeID with prefix '$prefix', but '$typeId' has prefix '$actual'" }
        return factory.apply(typeId)
    }

    /** Returns the id of this type for [uuid]. */
    fun fromUuid(uuid: UUID): T = factory.apply(TypeIdParser.encode(prefix, uuid))
}
