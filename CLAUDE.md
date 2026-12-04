# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

**idkit** is a Kotlin/JVM library providing thread-safe ID generators: Snowflake (Long), Flake (configurable Long), UUID v7, ULID, NanoID, and TypeID. Published to Maven Central as `io.github.dornol:idkit`.

## Build Commands

```bash
./gradlew build          # Build and run tests
./gradlew test           # Run all tests
./gradlew test --tests "io.github.dornol.idkit.flake.SnowflakeIdGeneratorTest"  # Run a single test class
./gradlew publish        # Publish to Maven Central (requires credentials in ~/.gradle/gradle.properties)
./gradlew updateKotlinAbi  # Regenerate api/*.api dumps after an intentional public API change (checked by `check`)
dornguard check --changed --format agent  # Code quality policy in .dornguard.yml (kotlin, kotlin-review, format)
```

On Windows, use `./gradlew.bat` instead of `./gradlew`.

## Tech Stack

- **Language:** Kotlin 2.4.10, targeting JVM 17 (every module uses `jvmToolchain(17)`)
- **Build:** Gradle with Kotlin DSL
- **Testing:** JUnit 6
- **Logging:** SLF4J API
- **Docs:** Dokka (generates javadocJar for Maven Central)
- **Publishing:** Vanniktech Maven Publish plugin → Central Publishing Portal

## Architecture

All generators implement the common `IdGenerator<T>` interface (`src/main/kotlin/.../idkit/IdGenerator.kt`) with a single `fun nextId(): T` method.

### Parsers

Each time-ordered generator has a matching parser:
- `FlakeIdParser` — decomposes a `Long` id into `FlakeComponents(timestamp, datacenterId, workerId, sequence)`. Has `FlakeIdParser.of(generator)` for mirroring a live generator's layout.
- `UlidParser` (object) — `timestampOf`, `toBytes`, `fromBytes`, `isValid`. ULID encode/decode helpers live in `UlidCodec.kt` as package-internal top-level functions so the generator and parser share a single implementation.
- `UuidV7Parser` (object) — `timestampOf` (strict v7 check) and `rawTimestampOf` (no version check).

`TypeIdParser` (object, `IdParser<String, TypeIdComponents>`) implements TypeID spec v0.3. The suffix is the ULID bit layout in lowercase, so it reuses the internal `encodeUlid` / `withDecodedUlid` from `UlidCodec.kt`; `TypeIdGenerator` wraps any `IdGenerator<UUID>` (UUID v7 by default); `TypeIdType<T>` binds a prefix to a wrapper type (typed ids), and `IdGenerator.map` wraps any generator's ids.

NanoID deliberately has no parser: it is pure random and carries no recoverable metadata.

All three parsers expose `minIdAt(instant)` / `maxIdAt(instant)` (slice-granular key-range bounds for time-range queries); the shared `Instant` → epoch-ms conversion lives in `InstantMillis.kt`.

### Integration modules

- `idkit-jackson` — `@JsonStringId` + `IdKitJacksonModule` (Jackson 3, `tools.jackson`). The annotation is resolved by an `AnnotationIntrospector` inserted by the module, so it does nothing without the module. Not service-loaded on purpose: Spring Boot 4 calls `findAndAddModules()` by default, which would bypass `idkit.jackson.enabled=false`.
- `idkit-hibernate` — `@IdKitGenerated` (`@IdGeneratorType`) backed by `IdKitIdentifierGenerator`. Generators come from the Hibernate settings `idkit.hibernate.generator` / `idkit.hibernate.generators`. Compiled against Hibernate 6.6; the `testHibernate7` task re-runs the same tests on Hibernate 7.x, so only APIs present in both lines may be used (no-arg constructor + `AnnotationBasedGenerator.initialize(annotation, member, context)`).
- Both are wired into Spring Boot by `IdKitJacksonAutoConfiguration` / `IdKitHibernateAutoConfiguration` in `idkit-spring-boot-autoconfigure`.
- `LongIdEncoding` / `@EncodedId` (core, `encoding` package) are framework-free; `IdKitWebMvcAutoConfiguration` / `IdKitWebFluxAutoConfiguration` register `IdKitFormatters` (the `@EncodedId` formatter and the TypeID ↔ `TypeIdComponents` converters) with Spring MVC or WebFlux. Spring's binder falls back to plain number conversion when a formatter fails, so decimal ids still bind; tests pin that behavior.
- `idkit-jdbc`'s integration suite is one contract class (`JdbcWorkerIdLeaseStoreContract`) run per database (PostgreSQL, MySQL, MariaDB, SQL Server, Oracle); Oracle runs through HikariCP because an unpooled Oracle connection opens slower than the sub-second test TTLs renew, the others run unpooled. Fault injection that matches PostgreSQL's SQL text lives in `JdbcFencingFaultInjectionIntegrationTest`, proxies in `JdbcIntegrationTestSupport.kt`. Retry loops around JDBC calls must catch `Exception`, not `RuntimeException`: an outage surfaces as a checked `SQLException`. On MySQL/MariaDB the fencing token advance (`advanceMySqlToken`, and `R2dbcFencingTokenValidator.advanceMySql`) updates an existing row with a conditional `UPDATE` and uses `INSERT IGNORE` only for a new one: a duplicate-key `INSERT IGNORE` takes a shared lock, and upgrading it deadlocks concurrent writers (the contracts' burst tests catch this). Its race branches are pinned by the `MySQL advance - ...` contract tests, which run a statement on a second connection right before a chosen statement executes, on a READ COMMITTED transaction (under REPEATABLE READ the first `UPDATE`'s gap lock rules some of those interleavings out).
- `idkit-r2dbc` mirrors `idkit-jdbc` over R2DBC (PostgreSQL, MySQL, MariaDB, SQL Server, Oracle) on the same tables. `WorkerIdLeaseStore` is blocking, so the store composes publishers with Reactor and blocks with `operationTimeout` on idkit's own threads. Its integration suite is one contract class (`R2dbcWorkerIdLeaseStoreContract`) run per database; MySQL-family drivers may report an unchanged row as 0 updated, so a 0-row heartbeat is confirmed by reading the owner before the lease is declared lost. The fencing classes are reactive first (`Mono` APIs) with blocking adapters; r2dbc-postgresql runs a statement only as its `Result` is consumed, so the executor drains `Result`s from the side effect. Shared plumbing lives in `R2dbcSupport.kt`. Blocking adapters must wait with `blockWithin(timeout)`, never plain `block(timeout)`: oracle-r2dbc cancels synchronously and waits for the running statement, so cancellation is moved to another thread (`R2dbcFencingArgumentTest` pins this). `R2dbcFencingFaultInjectionIntegrationTest` wraps a real PostgreSQL factory in a proxy that fails chosen statements, to pin the retry rules. The contract runs once more through an r2dbc-pool `ConnectionPool` (`PooledPostgresR2dbcWorkerIdLeaseStoreIntegrationTest`) so pooled connection reuse is covered; the other databases run unpooled on purpose, the harshest path. The exception is the two 16-thread burst tests, which run through a 16-connection pool (`withPool`): they test lock contention, and hundreds of fresh connections in a few seconds can exhaust Oracle XE's server processes on a CI runner, failing the tests after them. `R2dbcIdKitAutoConfiguration` warns when the factory it uses is not pooled; `R2dbcPoolDetection` checks by class name (r2dbc-pool stays optional) through `Wrapped.unwrap()`, because the pool's metadata delegates to the driver.
- `idkit-redis` compiles against Lettuce 7.x; `integrationTestOldestLettuce` re-runs its integration tests with Lettuce forced to 6.8 (Boot 4.0's managed version), so stick to Lettuce APIs present in both.
- Spring Boot support is Boot 4 only. `idkit-spring-boot-autoconfigure` compiles against the `spring-boot-dependencies` BOM (`springBoot` in the version catalog, the oldest supported 4.x line); `samples/spring-boot-consumer` runs on the newest Boot 4 release. Boot 4 classes live in per-feature modules (`spring-boot-health`, `spring-boot-hibernate`, `spring-boot-jackson`, `spring-boot-jdbc`, ...).
- The compile baselines (`springBoot`, `jackson`, `hibernate` in the version catalog) are held to patch updates in `.github/dependabot.yml`; raise them deliberately, not through Dependabot. Pin the extra verification versions (`hibernate7Version`, `oldestLettuceVersion`) with `resolutionStrategy.eachDependency`, never a `"group:name:$version"` string: Dependabot treats such strings as declarations and rewrites the pin to the version it bumps the main dependency to.
- `idkit-bom` (`java-platform`) manages every library module. The list of library modules and their
  JPMS `Automatic-Module-Name`s lives once in the root `build.gradle.kts` (`idkitLibraryModules`); the
  BOM reads it, and `verifyModuleNames` / `verifyBom` (part of root `check`) fail on a missing module
  name, a split package, or a BOM that drifts from the list. Add a new published module there.

### Worker ID assignment

`io.github.dornol.idkit.worker.WorkerIdSource` derives a `workerId` from runtime context (hostname, K8s StatefulSet ordinal, env var, MAC). Pure helpers (`hash`, `parseOrdinal`, `fromEnv(..., env = ...)`) take the source string/map as arguments so tests can exercise them without mutating the JVM's environment.

### Testing utilities

`io.github.dornol.idkit.testing` provides `TestClock` (a mutable clock backed by `AtomicLong`) and factory functions that wire each generator family's `currentEpochMillis()` seam to it (`testSnowflakeIdGenerator`, `testFlakeIdGenerator`, `testUlidIdGenerator`, `testUuidV7IdGenerator`). `deterministicUlidIdGenerator` additionally zeros the ULID randomness seed so two runs emit byte-identical sequences — useful for snapshot tests.

### Generator Hierarchy

- `FlakeIdGenerator` (open class) — configurable bit layout (timestamp/datacenter/worker/sequence bits), custom epoch, and adjustable timestamp resolution via `timestampDivisor`. Thread safety via `@Synchronized`.
- `SnowflakeIdGenerator` extends `FlakeIdGenerator` — fixed Twitter Snowflake layout (41/5/5/12 bits), no additional logic.
- `UuidV7IdGenerator` (open class) — standalone implementation producing `java.util.UUID`. Uses `AtomicLong` + CAS for monotonic timestamps; randomness via `ThreadLocalRandom`. `nextId()` is `final override`; `currentEpochMillis()` is a `protected open` test seam that mirrors the one on `FlakeIdGenerator` and `UlidIdGenerator`.
- `UlidIdGenerator` (open class) — 26-char Crockford Base32 string. 48-bit timestamp + 80-bit randomness, monotonic within a ms via randomness increment. Thread safety via `@Synchronized`.
- `NanoIdGenerator` — compact URL-safe random string (21 chars / 64-char alphabet by default). **Not time-ordered**; backed by `SecureRandom`. Fills the "opaque public identifier" slot.

### Key Design Decisions

- Clock regression handling (Flake/Snowflake, since 3.0.0): configurable via `clockRegressionTolerance: Duration` (default 10 ms). Within tolerance the generator pins the internal timestamp to the last-emitted value and absorbs the regression; sequence overflow under a pinned clock borrows one slice ahead. Beyond tolerance — or on any backward movement when tolerance is `Duration.ZERO` — `ClockMovedBackwardsException` is thrown. UUID v7 and ULID hold the previously observed timestamp and increment their internal counter/randomness to preserve monotonicity (no drift cap).
- Sequence overflow in Flake/Snowflake: in strict mode (`clockRegressionTolerance = ZERO`) the generator busy-spins (`Thread.onSpinWait()`) until the next time slice. In tolerant mode (default) it immediately advances (borrows) the internal timestamp one slice while the borrowed slice stays within the tolerance budget (measured in real ms). When a slice is wider than the tolerance (`timestampDivisor > tolerance`) it cannot borrow and busy-spins like strict mode, for up to `timestampDivisor + tolerance` ms while holding the monitor; with narrow slices an exhausted budget throws `ClockMovedBackwardsException`.
- UUID v7 uses RFC 9562 §6.2 Method 1 (fixed-length dedicated counter): the 12-bit `rand_a` field is a monotonic counter packed with the timestamp into a single `AtomicLong`, updated via CAS.
- ULID follows the spec's monotonic profile: within the same ms the 80-bit randomness is incremented by 1, so the emitted 26-char strings compare lexicographically in generation order.

## CI/CD

GitHub Actions workflow (`.github/workflows/maven-publish.yml`) triggers on version tags (`*.*.*`), builds and verifies with JDK 21 (Temurin, Java 17 toolchain), and publishes to Maven Central.

`.github/workflows/test.yml` also has a `native-smoke` job: it builds `samples/spring-boot-consumer` as a GraalVM native image per lease backend (`-PnativeBackend=jdbc|redis|r2dbc`; Spring AOT freezes conditions at build time) and runs `NativeSmokeRunner` against PostgreSQL/Redis services. The runner also calls the sample's own endpoints (`@EncodedId`, TypeID binding, `@ValidTypeId`) and exits; the r2dbc image is an R2DBC-only application (DataSourceAutoConfiguration excluded) and checks that Boot pooled its `ConnectionFactory` (the sample uses `spring-boot-starter-data-r2dbc`, which brings `r2dbc-pool`) and R2DBC fencing. Boot registers `R2dbcConnectionDetails` only when `spring.r2dbc.url` is set and AOT freezes that condition, so `processAot` passes a placeholder URL for the r2dbc image; application records that Jackson reads need `@RegisterReflectionForBinding`. idkit ships no native hints because none are needed; if a change adds reflection or resources, this job is what catches it.

## Code Conventions

- Source language is Kotlin; comments and documentation are in English.
- Test method names use Kotlin backtick syntax with descriptive English phrases (e.g., `` `ids are strictly increasing and positive` ``).
- Package structure: `io.github.dornol.idkit` with sub-packages `flake`, `uuidv7`, `ulid`, `nanoid`, `typeid`, `encoding`, `validation`, `worker`, and `testing` (plus `jackson`, `hibernate`, `jdbc`, `redis`, `spring.boot` in their modules).
