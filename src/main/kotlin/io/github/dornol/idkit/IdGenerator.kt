package io.github.dornol.idkit

import java.util.function.Function

/**
 * Contract for id generators that emit values of type [T].
 *
 * Implementations must be thread-safe: [nextId] and [nextIds] may be called concurrently from
 * any number of threads. Concrete generators document their exact concurrency strategy
 * (e.g., `@Synchronized`, CAS, or per-thread state).
 */
interface IdGenerator<T> {

    /** Generates a single id. */
    fun nextId(): T

    /**
     * Generates [count] ids in a single call.
     *
     * The default implementation simply calls [nextId] [count] times. Generators backed by a
     * serialized section (for example Flake/Snowflake or ULID, which both use `@Synchronized`)
     * may override this to hold their internal monitor once for the whole batch, amortizing the
     * lock-acquire cost across the batch.
     *
     * @param count number of ids to generate; must be `>= 0`. When `0`, returns an empty list.
     * @return a fixed-size list of freshly generated ids in emission order.
     * @throws IllegalArgumentException if [count] is negative.
     * @since 2.3.0
     */
    fun nextIds(count: Int): List<T> {
        require(count >= 0) { "count must be >= 0, but was $count" }
        if (count == 0) return emptyList()
        return List(count) { nextId() }
    }

    /**
     * Returns a generator that applies [transform] to every id this generator emits, for example to
     * wrap ids in a type of their own so that ids of different entities cannot be mixed up:
     *
     * ```kotlin
     * @JvmInline value class OrderId(val value: Long)
     *
     * val orderIds: IdGenerator<OrderId> = SnowflakeIdGenerator(workerId = 1, datacenterId = 1).map(::OrderId)
     * ```
     *
     * From Java, `generator.map(OrderId::new)` works the same way with a record. The returned
     * generator delegates [nextIds] to this generator's [nextIds], so batching (if any) still applies.
     * [transform] must be thread-safe; it is called on the generating thread.
     *
     * @since 4.0.0
     */
    fun <R> map(transform: Function<in T, out R>): IdGenerator<R> = MappedIdGenerator(this, transform)
}

private class MappedIdGenerator<T, R>(
    private val delegate: IdGenerator<T>,
    private val transform: Function<in T, out R>,
) : IdGenerator<R> {
    override fun nextId(): R = transform.apply(delegate.nextId())

    override fun nextIds(count: Int): List<R> = delegate.nextIds(count).map(transform::apply)
}
