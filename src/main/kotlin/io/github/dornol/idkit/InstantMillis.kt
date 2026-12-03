package io.github.dornol.idkit

import java.time.Instant

/**
 * Converts [instant] to epoch milliseconds, truncating sub-millisecond precision toward the
 * past (so the result is the millisecond that *contains* [instant], also before 1970).
 *
 * Shared by the parsers' `minIdAt` / `maxIdAt` so every generator family interprets an
 * [Instant] bound identically.
 *
 * @throws IllegalArgumentException if [instant] is outside the `Long` millisecond range.
 */
internal fun epochMillisFloor(instant: Instant): Long = try {
    instant.toEpochMilli()
} catch (ex: ArithmeticException) {
    throw IllegalArgumentException("Instant $instant is outside the epoch-millisecond range", ex)
}
