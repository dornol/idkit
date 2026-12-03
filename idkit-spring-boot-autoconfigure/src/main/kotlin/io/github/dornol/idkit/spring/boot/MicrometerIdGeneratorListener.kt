package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGeneratorListener
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags

/**
 * Records the edge events of [IdGeneratorListener] as Micrometer meters.
 *
 * All meters are registered up front, so they report `0` until the first event:
 *  - `<prefix>.clock.regressions` (counter): wall-clock regressions observed by the generator
 *  - `<prefix>.clock.regression.drift` (summary, milliseconds): how far back the clock moved
 *  - `<prefix>.sequence.overflows` (counter): Flake/Snowflake sequence exhaustion within a slice
 *  - `<prefix>.counter.borrows` (counter): UUID v7 counter overflows that advanced the timestamp
 *
 * Each callback only increments a meter, so it is safe to run inside a generator's monitor.
 */
class MicrometerIdGeneratorListener @JvmOverloads constructor(
    registry: MeterRegistry,
    prefix: String = "idkit.generator",
    tags: Tags = Tags.empty(),
) : IdGeneratorListener {
    private val regressions = Counter.builder("$prefix.clock.regressions")
        .description("Wall-clock regressions observed while generating ids")
        .tags(tags)
        .register(registry)
    private val drift = DistributionSummary.builder("$prefix.clock.regression.drift")
        .description("How far the wall clock moved backwards")
        .baseUnit("milliseconds")
        .tags(tags)
        .register(registry)
    private val overflows = Counter.builder("$prefix.sequence.overflows")
        .description("Flake/Snowflake sequence exhaustion within a single time slice")
        .tags(tags)
        .register(registry)
    private val borrows = Counter.builder("$prefix.counter.borrows")
        .description("UUID v7 counter overflows that advanced the embedded timestamp")
        .tags(tags)
        .register(registry)

    override fun onClockRegression(driftMillis: Long) {
        regressions.increment()
        drift.record(driftMillis.toDouble())
    }

    override fun onSequenceOverflow() {
        overflows.increment()
    }

    override fun onCounterBorrow() {
        borrows.increment()
    }
}
