# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [4.0.0] - 2026-12-04

### Changed

- **Breaking:** every module now requires **Java 17** or newer (Java 17 bytecode); the core,
  `idkit-jdbc`, `idkit-redis`, and `idkit-hibernate` previously targeted Java 11. Applications still
  on Java 11 should stay on 3.x.
- **Breaking:** the Spring Boot modules (`idkit-spring-boot-autoconfigure`, the starters) require
  **Spring Boot 4.0+** (Spring Framework 7, Java 17) and no longer support Spring Boot 3. They are
  compiled against Boot 4.0 and verified with 4.2. `idkitHealthIndicator` is now a
  `org.springframework.boot.health.contributor.HealthIndicator` (Boot 4's health module). The core,
  JDBC, Redis, and Hibernate modules do not depend on Spring.
- `idkit-redis` is now verified against Lettuce 6.8 (the version Spring Boot 4.0 manages) in
  addition to the 7.x line it is compiled against, so Boot 4.0 applications whose dependency
  management pins Lettuce 6.8 are covered.
- **Breaking:** `WorkerIdSource` helpers default to `bits = 5` (`WorkerIdSource.DEFAULT_BITS`),
  the worker-id width of `SnowflakeIdGenerator`, instead of 10. Default results now fit a default
  Snowflake generator; pass `bits = 10` (or your layout's `workerIdBits`) to keep the old range.
  Note that hash-based ids (`hash`, `fromHostname`, `fromNetworkInterface`) are not unique: with 32
  values two hosts share a worker id with >50% probability at about 7 hosts. Prefer a distributed
  lease, `fromPodOrdinal`, or an explicit `fromEnv` value beyond tiny fleets.
- **Behavior change:** `WorkerIdSource.fromPodOrdinal` returns `null` outside Kubernetes (no
  `KUBERNETES_SERVICE_HOST`), so hosts such as `ip-10-0-1-245` fall back instead of being parsed as
  an ordinal. Inside Kubernetes an ordinal that does not fit in `bits` still throws.
- **Behavior change:** Redis and JDBC leases are invalidated on the *first* heartbeat that
  proves ownership was lost (key/row now held by another owner). Previously a failure threshold
  of 2 kept emitting ids for one more heartbeat while another process could already own the
  worker id.
- **Behavior change:** `WorkerIdSource.parseOrdinal` / `fromPodOrdinal` throw
  `IllegalArgumentException` when the StatefulSet ordinal does not fit in `bits`, instead of
  masking it onto another pod's worker id.
- **Behavior change:** ULID decoding (`UlidParser`, `@ValidUlid`) is case-insensitive as the ULID
  spec requires; lowercase and mixed-case strings are accepted. `I`, `L`, `O`, `U` remain invalid
  and encoding still emits uppercase. Validation does not normalize: store
  `UlidParser.canonicalize(value)` so case variants do not become distinct keys or mis-sort.
- **Behavior change:** the `idkit` actuator endpoint adds a `generators` list; its `generator`
  field is `null` when the context defines more than one `IdGenerator` bean (previously startup
  failed in that case).
- `JdbcWorkerIdLeaseStore.acquireAny` gains `initializeSchema` (default `true`) to skip DDL when
  the schema is managed by migrations. The table DDL runs at most once per store, while missing
  worker rows are re-inserted on every attempt so rows removed at runtime are healed.
- The core artifact depends on `kotlin-stdlib` instead of the empty, deprecated
  `kotlin-stdlib-jdk8` relocation artifact.
- Spring Boot: `idkit.backend` combined with a lease-less `idkit.generator.type` (UUID_V7, ULID,
  NANOID) now fails validation with a clear message.

### Added

- The Spring Boot integration (JDBC and Redis leases, `idkit-hibernate`, `idkit-jackson`, metrics)
  is verified in a GraalVM native image in CI; it needs no extra reachability metadata.
- Spring Boot: generators created by idkit (Snowflake/Flake with a lease backend, UUID v7, ULID)
  publish their edge events to Micrometer as `idkit.generator.clock.regressions`,
  `idkit.generator.clock.regression.drift`, `idkit.generator.sequence.overflows`, and
  `idkit.generator.counter.borrows`, tagged with the generator `type`
  (`IdKitGeneratorMetricsAutoConfiguration`, `MicrometerIdGeneratorListener`). The prefix is
  `idkit.metrics.generator-prefix`; `idkit.metrics.enabled=false` turns it off, and an application
  `IdGeneratorListener` bean replaces it (and is also passed to the generators without Micrometer).
- New artifact `io.github.dornol:idkit-bom`: import it as a platform (Gradle) or with
  `<scope>import</scope>` (Maven) and declare the idkit modules without versions, so all of them
  stay on the same release.
- Every jar declares a stable JPMS `Automatic-Module-Name` (`io.github.dornol.idkit`,
  `io.github.dornol.idkit.jdbc`, `io.github.dornol.idkit.redis`, `io.github.dornol.idkit.jackson`,
  `io.github.dornol.idkit.hibernate`, `io.github.dornol.idkit.spring.boot.autoconfigure`,
  `io.github.dornol.idkit.spring.boot.starter.jdbc`, `io.github.dornol.idkit.spring.boot.starter.redis`).
  Previously the module name was derived from the jar file name. The build verifies the names and
  that no package is split across jars.
- `RecoveringLeasedIdGenerator.create(...)` overload exposing `recoveryScheduler`,
  `recoveryRetryJitterMillis`, and `recoveryMaxRetryDelayMillis` to Java callers.
- `UlidParser.canonicalize(ulid)` returns the canonical uppercase form of a valid ULID.
- TypeID support (`io.github.dornol.idkit.typeid`, spec v0.3): `TypeIdGenerator("user")` emits
  `user_01h455vb4pex5vsknk084sn02q`-style ids backed by UUID v7 (or any `IdGenerator<UUID>`), and
  `TypeIdParser` encodes, validates, and decodes them (`prefixOf`, `uuidOf`, `timestampOf`,
  `minIdAt` / `maxIdAt`). Also `IdKitGenerators.typeId(prefix)`.
- `UlidParser.toUuid(ulid)` / `UlidParser.fromUuid(uuid)` convert losslessly between a ULID and a
  `java.util.UUID` holding the same 128 bits, for storing ULIDs in native `uuid` columns
  (PostgreSQL's unsigned byte order keeps ULID order).
- `FlakeIdParser`, `UlidParser`, and `UuidV7Parser` gain `minIdAt(instant)` / `maxIdAt(instant)`,
  the smallest and largest id of the time slice containing an instant, for turning a time range
  into a primary-key range (`WHERE id >= minIdAt(from) AND id < minIdAt(to)`).
- New module `idkit-jackson`: `@JsonStringId` writes `Long` ids (and `long[]`, collections, map
  values of `Long`) as JSON strings so JavaScript clients keep every digit, and reads them back
  from strings or numbers with strict validation. `IdKitJacksonModule(allLongsAsStrings = true)`
  applies this to every `Long`. Targets Jackson 3 (`tools.jackson`). Registered automatically by
  Spring Boot (`idkit.jackson.enabled`, `idkit.jackson.all-longs-as-strings`); deliberately not
  service-loaded, so `findAndAddModules()` does not override `idkit.jackson.enabled=false`.
- New module `idkit-hibernate`: `@IdKitGenerated` / `@IdKitGenerated("name")` assigns entity ids
  from shared idkit generators, configured through the `idkit.hibernate.generator(s)` Hibernate
  settings (`IdKitHibernate.settings(...)`). Spring Boot exposes the `IdGenerator` beans
  automatically (`idkit.hibernate.enabled`). Supports Hibernate 6.6 and 7.x.
- New module `idkit-r2dbc`: `R2dbcWorkerIdLeaseStore` leases worker identities through R2DBC
  (PostgreSQL, MySQL, MariaDB, SQL Server, Oracle) with the same table, fencing tokens, heartbeat, and recovery
  behavior as `idkit-jdbc`. Spring Boot: `idkit.backend=r2dbc`, `idkit.r2dbc.*`, and the new
  `idkit-spring-boot-starter-r2dbc`. The store blocks on idkit's own threads; ID generation never
  touches the database. The auto-configuration logs a warning at startup when the
  `ConnectionFactory` it uses is not pooled (add `io.r2dbc:r2dbc-pool`; `spring-boot-starter-data-r2dbc`
  already includes it).
- `R2dbcFencedOperationExecutor` and `R2dbcFencingTokenValidator`: non-blocking fencing over R2DBC
  (`executeWithConnection` returns `Mono<FencedOperationResult>`; `acceptAsync` / `currentAsync`),
  also implementing the blocking contracts, on the tables `idkit-jdbc` uses.
- `IdGenerator.map(transform)` wraps every id, e.g. in a Kotlin value class or a Java record, and
  keeps the source generator's batching. `TypeIdType<T>(prefix, factory)` binds a TypeID prefix
  to a wrapper type: `nextId()`, `parse` (checks the prefix), `isValid`, and `fromUuid`.
- `@ValidTypeId` (optionally restricted with `prefixes`) and `@ValidNanoId` (`size`, `alphabet`)
  Bean Validation constraints.
- `LongIdEncoding` (`BASE62`, 11 characters; `CROCKFORD_BASE32`, 13 characters) encodes any `Long`
  id as fixed-width text and decodes it back. For non-negative ids the strings sort in numeric order.
- Spring MVC / WebFlux binding (`IdKitWebMvcAutoConfiguration`, `IdKitWebFluxAutoConfiguration`,
  `idkit.web.enabled`): `@EncodedId` `Long` parameters accept the encoded form, and TypeID strings
  bind to `TypeIdComponents`.
  `IdKitFormatters.register(registry)` adds the same formatters outside Boot.

### Removed

- **Breaking:** the `heartbeatFailureThreshold` constructor parameter of
  `JdbcWorkerIdLeaseStore` / `RedisWorkerIdLeaseStore` and the Spring Boot property
  `idkit.heartbeat-failure-threshold`. With ownership loss failing closed immediately and
  transient errors bounded by the local lease deadline, it no longer had any effect. Remove it
  from constructor calls; a leftover Spring property is ignored by binding and flagged by IDE
  metadata. To tolerate more transient renewal failures, shorten `heartbeatIntervalMillis` /
  `idkit.heartbeat-interval`, which now only needs to be shorter than the lease TTL.

### Fixed
- `JdbcWorkerIdLeaseStore.acquireAny` and the Spring Boot startup acquisition
  (`idkit.acquisition-attempts`) now retry when the database is unreachable. A JDBC outage
  surfaces as a checked `SQLException`, which the retry loops did not catch, so the first failure
  aborted acquisition (and application startup) without using the remaining attempts.
- MySQL/MariaDB fencing (`JdbcFencingTokenValidator`, `JdbcFencedOperationExecutor`, and their
  R2DBC counterparts) no longer deadlocks under concurrent token advances on one resource. The
  token advance took a shared lock with `INSERT IGNORE` and upgraded it, so concurrent callers
  deadlocked often enough to exhaust the conflict retries and fail with `40001`. An existing row
  is now advanced with a conditional `UPDATE`; `INSERT IGNORE` is only used for a new resource.
- Spring Boot: an invalid `idkit.jdbc.clock-skew-allowance`, `idkit.heartbeat-interval`, or
  `idkit.lease-namespace` is reported by its property name for every backend, instead of by the
  lease store's constructor argument (e.g. `clockSkewAllowanceMillis must be >= 0`).
- `JdbcWorkerIdLeaseStore.migrationSql` for MySQL and MariaDB no longer includes
  `ALTER TABLE ... ADD COLUMN fencing_token`, which failed with a duplicate-column error on the
  new table the script itself creates. `initialize` still upgrades tables from older versions.

- Spring Boot: the JDBC/Redis lease and recovery metrics were never registered with the
  `MeterRegistry` that Spring Boot auto-configures, because the idkit metrics auto-configurations
  were evaluated before Boot's metrics auto-configurations. They now run after them.
- Spring Boot JDBC/Redis lease Micrometer meters were registered under the literal name
  `${properties.metrics.prefix}...` instead of the configured prefix.
- Redis leases derived their local deadline from the response time, overestimating ownership by
  the round-trip latency; the deadline is now anchored to the request time.
- `RecoveringLeasedIdGenerator`: a failure while releasing the expired lease no longer closes the
  freshly acquired replacement, and throwing metrics callbacks or unexpected errors can no longer
  stop the recovery loop permanently.
- `RecoveringLeasedIdGenerator` keeps one generator per `(workerId, datacenterId)` and reuses it
  whenever that identity is acquired again (including A → B → A), instead of building a fresh
  one that could re-emit ids from a window where the old generator ran ahead of the wall clock.
  `generatorFactory` is now called at most once per identity.
- A throwing `JdbcLeaseMetrics` / `RedisLeaseMetrics` sink can no longer cancel the lease
  heartbeat (letting the lease lapse, or delaying detection of an ownership loss until the local
  deadline) or make lease acquisition fail.
- Flake/Snowflake with `timestampDivisor > 1` measured clock drift as whole slices: a 1 ms
  regression across a slice boundary was treated as a full slice and threw, and sequence
  overflow threw instead of waiting when a slice was wider than `clockRegressionTolerance`.
- The `idkit` actuator endpoint now reports the lease selected by recovery and no longer fails
  startup when the application defines several `IdGenerator` beans.
- `UuidV7Parser.isValid(CharSequence)` / `@ValidUuidV7` reject non-canonical strings such as
  `0-0-7000-8000-0` that `UUID.fromString` accepts.
- JDBC helpers restore the connection's auto-commit mode before returning it to the pool, and a
  failed lease construction no longer counts as two acquisition failures.
- `RedisFencedScriptExecutor` advances the fencing token when the operation script returns early,
  while `return false` / `return 0` still aborts without consuming the token (as before).
- `UlidIdGenerator` rejects clocks outside the 48-bit range instead of emitting a wrapped
  timestamp; `FlakeIdParser.timestampOf` rejects ids whose timestamp overflows.
- `JdbcFencedOperationExecutor` no longer surfaces raw constraint or deadlock errors when callers
  race on a new resource (unique violations from `MERGE` on SQL Server/Oracle, deadlocks on
  MySQL/MariaDB): the token advance is retried, while a failure after the side effect started is
  never retried. Only genuine races are retried — unique violations, deadlocks, and serialization
  failures — not NOT NULL, CHECK, or foreign-key violations.
- Redis fencing (`RedisFencingTokenValidator`, `RedisFencedScriptExecutor`) compares tokens
  exactly; Lua's double-based `tonumber` treated tokens above 2^53 as equal. A corrupted stored
  token now raises a script error.

## [3.2.2] - 2026-08-14

### Fixed

- Spring Boot 4 JDBC auto-configuration now orders itself after the Boot 4 `DataSource`
  auto-configuration without linking against the Boot 3-only class name.
- All Maven Central publications now use automatic release after Portal validation.

## [3.2.1] - 2026-08-14

### Fixed

- JDBC Spring Boot auto-configuration now discovers a Docker Compose-provided `DataSource` when
  running on newer Spring Boot versions. The `DataSource` condition is evaluated when the lease
  store bean is created instead of prematurely excluding the entire auto-configuration class.

## [3.2.0] - 2026-08-14

Operational resilience, distributed lease recovery, and release tooling improvements.

### Added

- Automatic lease recovery after heartbeat failure, including generator reconstruction and
  configurable exponential backoff, jitter, and maximum retry delay.
- Lease namespaces so independent services can share one JDBC table or Redis key prefix while
  keeping worker allocation domains separate.
- Startup jitter and bounded acquisition retries to reduce synchronized startup load and reconnect
  storms across large fleets.
- Chaos and prolonged-outage coverage for lease recovery, including in-flight recovery shutdown
  races and repeated backend failures.
- Shared Spring Boot configuration validation and acquisition policy to keep JDBC and Redis
  behavior consistent.

### Changed

- Redis local lease deadlines now use a monotonic effective clock, preventing a wall-clock rollback
  from extending a locally held lease.
- SQL identifier validation is centralized across JDBC lease and fencing components.
- Spring Boot auto-configuration coverage is now held to the same 75% minimum as other modules.
- Release metadata and publication verification cover all six Maven Central artifacts.

### Fixed

- Lease recovery remains usable through transient backend failures until the last confirmed local
  TTL deadline, while definitive ownership loss still fails closed.
- Recovery and startup retry paths preserve interruption status and avoid leaking replacement leases
  during close races.

## [3.1.0] - 2026-08-13

Operational lease and distributed fencing improvements:

- Added JDBC and Redis lease integrations with database dialect support, health inspection,
  heartbeat callbacks, graceful shutdown, Micrometer metrics, and fencing tokens.
- Added durable JDBC/Redis fencing validators and atomic fenced operation executors.
- Added concurrent, rollback, stale-owner, and multi-database integration coverage.

### Migration from 3.0.0

- JDBC lease initialization adds `fencing_token` to existing lease tables when missing; production
  deployments may pre-apply this additive schema change with their migration tool.
- Configure the same Redis key prefix during rolling upgrades.
- Fencing protects a downstream side effect only when the token check and side effect use one of
  the provided atomic executors.

## [3.0.0] - 2026-04-23

Major release. Reshapes how `FlakeIdGenerator` and `SnowflakeIdGenerator` respond to a backward-moving wall clock. The 2.x behaviour — throw on any single-millisecond regression — turned routine NTP slews, container pauses, and VM resume events into operator-visible errors. 3.0.0 introduces a configurable tolerance budget (10 ms by default) that absorbs those small regressions while still catching genuinely large clock steps. Applications that want the old fail-fast semantics can opt back in with one parameter.

### ⚠️ Breaking Changes

- **`FlakeIdGenerator` / `SnowflakeIdGenerator` clock regression handling**: by default a backwards clock movement of up to 10 ms is now *absorbed* rather than thrown. The generator pins the internal timestamp to the last-emitted value and consumes the sequence space of that pinned slice; a subsequent sequence overflow under the pinned clock borrows one slice ahead ("borrow from the future"), as long as the internal timestamp stays within the tolerance budget. Regressions beyond the budget still throw `ClockMovedBackwardsException` exactly as before.

  Applications that depended on fail-fast behaviour — for instance, surfacing every backward clock tick as an operational alert — must explicitly opt in:

  ```kotlin
  // Preserve 2.x behaviour: throw on any backwards movement
  SnowflakeIdGenerator(
      workerId = 1,
      datacenterId = 2,
      clockRegressionTolerance = Duration.ZERO,
  )
  ```
- **`FlakeIdGenerator` constructor parameter order**: `clockRegressionTolerance` is inserted between `workerId` and `clock`. Kotlin callers using named arguments are unaffected; positional callers must insert the new parameter.

### Added

- **`FlakeIdGenerator.clockRegressionTolerance: Duration`** — new constructor parameter propagated through `SnowflakeIdGenerator`. `Duration.ZERO` restores strict fail-fast; positive values define how far the internal timestamp may lead the wall clock before the generator refuses to emit another id. The default lives as `FlakeIdGenerator.DEFAULT_CLOCK_REGRESSION_TOLERANCE` (`Duration.ofMillis(10)`, `@JvmField` for Java callers).
- **`testFlakeIdGenerator` / `testSnowflakeIdGenerator`** factory functions (in `io.github.dornol.idkit.testing`) now accept `clockRegressionTolerance` and `listener` parameters, so tests can exercise the new feature without dropping down to the full `FlakeIdGenerator` constructor.
- **`RELEASING.md`** — release checklist for this repo: pre-release verification, the two-line tag push, post-release verification on Central, and rollback guidance.
- **`.github/workflows/test.yml`** — CI runs `./gradlew build` on every push to `main` and every PR targeting it. Previously no test CI existed; changes were pushed straight to main.
- **`.github/dependabot.yml`** — weekly PRs for the Gradle and github-actions ecosystems, capped at 5 open per ecosystem.

### Changed

- **`IdGeneratorListener.onClockRegression(driftMillis)`** now fires on *absorbed* regressions as well as thrown ones. Previously the callback was invoked only immediately before a `ClockMovedBackwardsException` throw. Listeners that only wanted to observe fatal regressions should add an `if (driftMillis > tolerance)` guard; most observability use cases want both signals.
- **Sequence-overflow behaviour under tolerant mode**: when the sequence bits exhaust within one timestamp slice, the generator now advances the internal timestamp immediately (borrowing one slice) instead of busy-waiting for the wall clock to tick. Under strict mode (`Duration.ZERO`) the legacy `Thread.onSpinWait()` behaviour is unchanged. In practice this means the tolerant-mode generator can absorb a brief throughput burst that exceeds the sequence-per-ms ceiling, bounded by the tolerance budget.
- **JMH benchmark generators** under `src/jmh/kotlin/` now explicitly configure `clockRegressionTolerance = Duration.ZERO` for their Flake/Snowflake instances. Without that, a 10-second measurement iteration at max throughput can exhaust the tolerance budget and trip the exception — benchmark characteristic, not a production concern.

### Migration

Most applications need no change: the new default is net more permissive, so 2.x code that never tripped the old fail-fast check will behave identically under 3.0.0. Three cases require action:

1. **You explicitly handle `ClockMovedBackwardsException` on every clock tick** — e.g., surfacing it as a 5xx or firing an alert. Pass `Duration.ZERO` to preserve fail-fast:
   ```kotlin
   SnowflakeIdGenerator(workerId, datacenterId, clockRegressionTolerance = Duration.ZERO)
   ```
2. **You were catching the exception and retrying** — for instance, a Spring `@Retryable(value = [ClockMovedBackwardsException::class])` handler. The retry is still correct but now rarely triggers. The new default already absorbs the common case, so your retry logic becomes a safety net for large regressions only; no code change required.
3. **You positionally construct `FlakeIdGenerator`** (not `SnowflakeIdGenerator`) — update the call to insert a `clockRegressionTolerance` argument or switch to named arguments. Most code in the wild uses named arguments already.

A short write-up of the industry context that motivated this change (Twitter Snowflake, Meituan Leaf, Sonyflake, RFC 9562 UUID v7, f4b6a3 uuid-creator) lives in the Git history of commit `a7c9fac`.

## [2.3.0] - 2026-04-22

Minor release. Adds batch id generation, Jakarta Bean Validation constraints, a JMH benchmark suite, a `java.time.Clock` seam unified across generators, and an edge-event listener interface. All changes are additive — existing callers and tests compile and run without modification.

### Added

- `IdGenerator.nextIds(count: Int): List<T>` — default interface method that generates `count` ids in one call. `FlakeIdGenerator` and `UlidIdGenerator` override it so their `@Synchronized` monitor is acquired once for the whole batch rather than once per id, which is measurably cheaper under contention for pre-allocation workloads (bulk SQL inserts, etc.). `UuidV7IdGenerator` and `NanoIdGenerator` use the default loop because their internal strategies (CAS, per-thread `SecureRandom`) are not lock-based and get no benefit from batching the sync region.
- `io.github.dornol.idkit.validation` — Jakarta Bean Validation constraints for ULID and UUID v7. `@ValidUlid` accepts `String`/`CharSequence` and delegates to `UlidParser.isValid`. `@ValidUuidV7` applies to both `java.util.UUID` and textual UUID strings (the string form parses then checks `version() == 7`). `null` is accepted by both — compose with `@NotNull` if you need to reject it. The `jakarta.validation-api` dependency is declared `compileOnly`, so consumers who do not wire a validation engine on their classpath incur no transitive cost.
- `UuidV7Parser.isValid(uuid: UUID)` / `isValid(text: CharSequence)` — boolean mirror of `UlidParser.isValid`, routed through by the new `@ValidUuidV7` validators so the v7 version-check lives in exactly one place.
- JMH benchmark suite under `src/jmh/kotlin/` (wired via the `me.champeau.jmh` Gradle plugin):
  - `GeneratorThroughputBenchmark` — single-thread `nextId()` latency across all 5 generators.
  - `ContentionBenchmark` — 8-thread throughput; surfaces the cost difference between `@Synchronized`, CAS, and per-thread state strategies.
  - `BulkBenchmark` — compares a `List(N) { gen.nextId() }` loop against `gen.nextIds(N)` at batch sizes 10/100/1000 for Snowflake and ULID.
  Run with `./gradlew jmh` (or `-Pjmh.includes=<pattern>` to scope). The benchmarks are excluded from the published jar.
- **`java.time.Clock` seam** — `FlakeIdGenerator`, `SnowflakeIdGenerator`, `UuidV7IdGenerator`, and `UlidIdGenerator` each gain an optional `clock: Clock = Clock.systemUTC()` constructor parameter. New code can inject a fake or fixed clock directly instead of subclassing and overriding `currentEpochMillis()`:
  ```kotlin
  val gen = SnowflakeIdGenerator(workerId = 1, datacenterId = 2, clock = Clock.fixed(...))
  ```
  The `protected open fun currentEpochMillis()` test seam is preserved for backward compatibility and now defaults to `clock.millis()`.
- `TestClock` now extends `java.time.Clock`, so it can be passed directly to any generator's `clock` parameter. Factory functions in `io.github.dornol.idkit.testing` (`testSnowflakeIdGenerator`, `testFlakeIdGenerator`, `testUlidIdGenerator`, `testUuidV7IdGenerator`) have been simplified internally to route through the new `clock` parameter instead of subclassing — external API is unchanged.
- **`IdGeneratorListener`** — optional callback hook for rare, operationally actionable events. Default is `IdGeneratorListener.NOOP`, so generators pay zero cost unless a listener is installed. Fires:
  - `onClockRegression(driftMillis: Long)` — Flake/Snowflake (just before throwing `ClockMovedBackwardsException`), ULID and UUID v7 (on strict-backwards clock observations; same-ms re-entry is NOT reported).
  - `onSequenceOverflow()` — Flake/Snowflake, when the sequence bits for the current timestamp slice are exhausted and the generator busy-waits for the next slice.
  - `onCounterBorrow()` — UUID v7, when the 12-bit monotonic counter overflows within one ms and the embedded timestamp is advanced ahead of the wall clock.
  There is intentionally no per-id counter — that kind of metric is better collected at the downstream request/insert layer. idkit does not take a dependency on Micrometer, OpenTelemetry, or any metrics facade; users wire their own (see README for a Micrometer example).

## [2.2.0] - 2026-04-21

Minor release. Adds runtime-context `workerId` helpers, a test-clock utility suite, and a clock seam on UUID v7 so it lines up with the other generators.

### Added

- `io.github.dornol.idkit.worker.WorkerIdSource` — helpers for deriving a `workerId` (and optionally a `datacenterId`) from runtime context. Pure functions (`hash`, `parseOrdinal`, `fromEnv(..., env = ...)`) plus convenience wrappers that read from the live environment (`fromHostname`, `fromPodOrdinal`, `fromNetworkInterface`). Separates "where the input comes from" from "how it's mapped to an id", so the same logic can be exercised deterministically in tests.
- `io.github.dornol.idkit.testing.TestClock` — a mutable `AtomicLong`-backed clock for deterministic testing. Exposes `set`/`advance`/`regress` in both `Duration` and `Long` forms. Ships with factory functions (`testSnowflakeIdGenerator`, `testFlakeIdGenerator`, `testUlidIdGenerator`, `testUuidV7IdGenerator`) that install the clock into each generator family's `currentEpochMillis()` seam.
- `deterministicUlidIdGenerator(clock)` — a ULID generator that is byte-identically reproducible across test runs (deterministic clock + zero-seeded randomness + spec's increment-by-one path). Useful for snapshot assertions.
- `UuidV7IdGenerator` now exposes a `protected open fun currentEpochMillis()` test seam, matching the seam on `FlakeIdGenerator` and `UlidIdGenerator`. `nextId()` is `final override` so the synchronization guarantee cannot be bypassed by a subclass.

### Changed

- `SnowflakeIdGenerator` is now `open class` so the testing-utility factory can return a subclass that overrides `currentEpochMillis()`. `UuidV7IdGenerator` likewise became `open class`. Both changes are source- and binary-compatible (visibility widening only).

## [2.1.0] - 2026-04-21

Minor release. Adds two new generator families (ULID, NanoID) and a parser trio for the time-ordered generators.

### Added

- `UlidIdGenerator` — produces 26-character [ULIDs](https://github.com/ulid/spec) encoded in Crockford's Base32 (48-bit timestamp + 80-bit randomness). Monotonic within a millisecond via the spec's randomness-increment profile, handles clock regression by holding the last observed timestamp, throws `IllegalStateException` on the practically unreachable 80-bit overflow. Thread-safe via `@Synchronized`; exposes `currentEpochMillis()` as a `protected open` test seam.
- `NanoIdGenerator` — compact, URL-safe, random string ids (21 chars / 64-char URL-safe alphabet by default, both configurable). Unlike the other generators, NanoID is **not time-ordered**; it fills the "opaque public identifier" slot (short URLs, session tokens, invite codes). Backed by a per-thread `java.security.SecureRandom` to avoid the shared-instance lock; collision profile matches UUID v4.
- `FlakeIdParser` — decomposes a Flake/Snowflake `Long` id into `FlakeComponents(timestamp, datacenterId, workerId, sequence)`. Ships with `FlakeIdParser.of(generator)` for same-process parsing; can also be constructed standalone with just the layout when parsing ids from another service.
- `UlidParser` — parses ULID strings: `timestampOf(String)`, `toBytes(String)` (16-byte big-endian), `fromBytes(ByteArray)`, `isValid(String)`.
- `UuidV7Parser` — parses UUID v7 values: `timestampOf(UUID)` (strict v7 check) and `rawTimestampOf(UUID)` (no version check, for interop with UUID v6 or pre-RFC-9562 v7 drafts).

### Changed

- ULID Base32 encode/decode logic extracted into package-internal top-level helpers in `UlidCodec.kt`. The generator and the parser share a single implementation — one source of truth for the bit layout.
- Flake/Snowflake bit-layout validation extracted into an internal `validateFlakeLayout(...)` helper so `FlakeIdGenerator` and `FlakeIdParser` cannot drift on which layouts they accept.
- Concurrent-test scaffolding extracted to `io.github.dornol.idkit.testutil.collectConcurrently` (test-only), eliminating six near-duplicate thread-pool + latch + concurrent-set blocks. As a side effect, worker exceptions now propagate to the caller's thread instead of being silently dropped.

## [2.0.1] - 2026-04-21

Patch release. Closes a narrow race in clock-regression handling discovered in a follow-up review. No API changes.

### Fixed

- `FlakeIdGenerator.waitForNextSlice` now throws `ClockMovedBackwardsException` when the wall clock is observed to regress during the busy-spin for the next time slice. Previously the top-level regression check in `nextId()` only covered the initial clock read; if NTP back-jumped after sequence overflow but before the first spin iteration, the loop would wait for the wall clock to catch up — potentially for minutes or hours, pinning one CPU core.

### Changed

- Documentation is now maintained in English. All KDoc, inline comments, and the README have been translated.
- POM metadata: added `inceptionYear` and an `issueManagement` entry pointing at GitHub Issues.

### Removed (internal)

- `LongHashMapBackedMutableMap` test helper. The comment claimed it avoided boxing, but the underlying `ConcurrentHashMap<Long, Boolean>` still boxed `Long` keys, so the class was a dead optimization. Tests now use `ConcurrentHashMap` directly.

## [2.0.0] - 2026-04-21

Large correctness and consistency release. Multiple breaking changes — consumers upgrading from 1.x should review the migration notes below.

### ⚠️ Breaking Changes

- **`SnowflakeIdGenerator` / `FlakeIdGenerator` parameter types**: `workerId` and `datacenterId` are now `Int` (were `Long`). Callers that pass `Long` literals or variables must switch to `Int`.
  - Before: `SnowflakeIdGenerator(workerId = 1L, dataCenterId = 2L)`
  - After:  `SnowflakeIdGenerator(workerId = 1, datacenterId = 2)`
- **`SnowflakeIdGenerator` parameter rename**: `dataCenterId` → `datacenterId` (matches `FlakeIdGenerator`). Kotlin named-argument callers must update.
- **`FlakeIdGenerator.maxWorkerId` / `maxDatacenterId`**: public `val` type narrowed from `Long` to `Int`.
- **`workerIdBits` upper bound**: now validated to be `1..31` (previously only `> 0`). Allows up to ~2.1B workers per shard — far beyond any realistic deployment.
- **`timestampBits > 0`**: now validated at construction. `timestampBits = 0` was previously accepted but failed at the first `nextId()` call.
- **Clock regression handling** (`FlakeIdGenerator` / `SnowflakeIdGenerator`): now throws `ClockMovedBackwardsException` (extends `IllegalStateException`) instead of silently pinning to the last observed timestamp. The legacy pin behavior, combined with a sequence overflow, could busy-spin for minutes or hours, consuming a full CPU core.
- **UUID v7 `rand_a` bit semantics**: the 12 `rand_a` bits now carry a monotonic counter (RFC 9562 §6.2 Method 1), not random data. Generated UUIDs are still spec-compliant v7 UUIDs, but callers that depended on `rand_a` being fully random must re-evaluate their assumptions.
- **Timestamp delta precision**: the `timestamp` field of generated IDs is now computed as `(now - epoch) / divisor` rather than `(now / divisor) - (epoch / divisor)`. When `timestampDivisor > 1` and `epoch` is not a multiple of the divisor, IDs will differ by up to ±1 unit in the timestamp field from those generated by 1.x.

### Added

- `io.github.dornol.idkit.flake.ClockMovedBackwardsException` — thrown on observed clock regression; carries `driftAmount` and `timestampDivisor` for programmatic handling.
- `FlakeIdGenerator.currentEpochMillis()` — `protected open` seam for injecting a fake clock in tests without reflection.
- UUID v7 monotonic counter guarantees strictly increasing `mostSignificantBits` even within a single millisecond.
- Test coverage for intra-ms monotonicity, global monotonicity under concurrency, clock regression handling, and timestamp-delta precision.

### Changed

- Internal refactor: `timestamp` and `timestampDelta` unified into a single delta-from-epoch value, eliminating an edge case where the same-slice check could diverge from the delta actually embedded in the ID.
- UUID v7 internals: `(timestamp:52 | counter:12)` packed into a single `AtomicLong`; updated atomically via CAS.
- Hot path micro-opt: UUID v7 `rand_b` now uses `ThreadLocalRandom.nextLong() and MASK` instead of the bounded `nextLong(0, 1L shl 62)` variant.
- Error messages on constructor validation now describe the constraint reason (e.g., "need at least 1 bit for sequence").
- CI now validates the Gradle wrapper jar on every push/PR.

### Fixed

- Constructor-validation failures no longer leave the generator in a half-initialized state. Internal mutable state (`lastGeneratedTimestamp`, `sequenceCounter`) is only committed once every check in `nextId()` passes, so a caught `ClockMovedBackwardsException` leaves the generator reusable once the wall clock recovers.
- `gradlew` is now marked executable in the repository (was `100644`, now `100755`).

### Migration

```kotlin
// 1.x
val gen = SnowflakeIdGenerator(workerId = 1L, dataCenterId = 2L)

// 2.0
val gen = SnowflakeIdGenerator(workerId = 1, datacenterId = 2)

// Clock regression: catch the new exception
try {
    id = gen.nextId()
} catch (e: ClockMovedBackwardsException) {
    // back off and retry, or alert ops
}
```

## [1.2.1] - 2026-01

### Fixed

- Typo: internal constant `UNUSE_BITS` → `UNUSED_BITS`.
- Improved constructor-validation error messages.

## [1.2.0] - 2025-11

### Added

- `FlakeIdGenerator`: Snowflake-derived generator with configurable bit layout, epoch, and timestamp resolution.

## [1.1.0] - 2025-11

### Added

- `UuidV7IdGenerator` producing `java.util.UUID` with `version = 7` and `variant = 0b10`.

## [1.0.0] / Earlier

- Initial `SnowflakeIdGenerator` with Twitter Snowflake bit layout (41/5/5/12).
- Vanniktech Maven Publish plugin for Central Publishing Portal.

[4.0.0]: https://github.com/dornol/idkit/releases/tag/4.0.0
[3.2.2]: https://github.com/dornol/idkit/releases/tag/3.2.2
[3.2.1]: https://github.com/dornol/idkit/releases/tag/3.2.1
[3.2.0]: https://github.com/dornol/idkit/releases/tag/3.2.0
[3.1.0]: https://github.com/dornol/idkit/releases/tag/3.1.0
[3.0.0]: https://github.com/dornol/idkit/releases/tag/3.0.0
[2.3.0]: https://github.com/dornol/idkit/releases/tag/2.3.0
[2.2.0]: https://github.com/dornol/idkit/releases/tag/2.2.0
[2.1.0]: https://github.com/dornol/idkit/releases/tag/2.1.0
[2.0.1]: https://github.com/dornol/idkit/releases/tag/2.0.1
[2.0.0]: https://github.com/dornol/idkit/releases/tag/2.0.0
[1.2.1]: https://github.com/dornol/idkit/releases/tag/1.2.1
[1.2.0]: https://github.com/dornol/idkit/releases/tag/1.2.0
[1.1.0]: https://github.com/dornol/idkit/releases/tag/1.1.0
