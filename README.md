# idkit

A small, fast collection of thread-safe ID generators for Kotlin/JVM.

Provided generators:
- **Snowflake** (`Long`, 64 bits) — strictly increasing ids using Twitter's 41/5/5/12 bit layout.
- **Flake** (`Long`, 64 bits) — Snowflake-derived generator with a customizable bit layout, epoch, and timestamp resolution.
- **UUID v7** (`java.util.UUID`) — RFC 9562 §6.2 Method 1 implementation with intra-millisecond monotonicity.
- **ULID** (`String`, 26 chars) — Crockford Base32 encoded, lexicographically sortable, monotonic within a millisecond.
- **NanoID** (`String`, 21 chars by default) — compact, URL-safe, cryptographically random. Not time-ordered — fills the "opaque public id" slot.
- **TypeID** (`String`, e.g. `user_01h455vb4pex5vsknk084sn02q`) — [TypeID spec](https://github.com/jetify-com/typeid) v0.3: a type prefix plus a UUID v7 in lowercase Base32.
- **JDBC / R2DBC / Redis worker leases** (optional modules) — automatic worker ID reservation with
  TTL, heartbeat, recovery, namespaces, and fencing tokens.

## Project info

- Language / runtime: Kotlin on JVM; every module requires **Java 17+** (Java 17 bytecode)
- Build JDK: 17 or newer; CI verifies JDK 17, 21, and 25
- Spring Boot integration: Spring Boot 4.0+ (Spring Framework 7); `idkit-jackson` needs Jackson 3
- Kotlin: 2.4.10, Gradle Kotlin DSL
- Tests: JUnit 6
- Coordinates: `io.github.dornol:idkit:4.0.0`

> **Upgrading from 3.x?** 4.0.0 is a major release; read the `[4.0.0]` section of
> [CHANGELOG.md](CHANGELOG.md) before upgrading. In short:
> - Every module requires **Java 17+**, and the Spring Boot modules require **Spring Boot 4.0+**.
>   Stay on 3.x for Java 11 or Spring Boot 3.
> - `WorkerIdSource` helpers default to `bits = 5`, the Snowflake worker-id width (was 10); pass
>   `bits = 10` to keep the old range. `fromPodOrdinal` returns `null` outside Kubernetes and
>   throws when an ordinal does not fit in `bits`.
> - `heartbeatFailureThreshold` / `idkit.heartbeat-failure-threshold` are removed: a lease now
>   fails closed on the first heartbeat that proves another owner holds it. Shorten the heartbeat
>   interval to tolerate more transient renewal failures.
> - ULID decoding is case-insensitive; store `UlidParser.canonicalize(value)` so case variants do
>   not become distinct keys.
> - New in 4.0.0: R2DBC leases (`idkit-r2dbc`), TypeID, `idkit-jackson`, `idkit-hibernate`, the
>   `idkit-bom`, and more; see the changelog.

> **Upgrading from 2.x?** 3.0.0 changes the default clock-regression response
> for Snowflake/Flake (see the `[3.0.0]` section in [CHANGELOG.md](CHANGELOG.md)).

> **Upgrading from 3.2.0?** 3.2.1 fixes JDBC auto-configuration with Spring Boot Docker Compose
> DataSource discovery. Existing 3.2.0 lease configuration remains source-compatible.

> **Upgrading from 3.2.1?** 3.2.2 adds Spring Boot 4 JDBC auto-configuration compatibility and
> automatic Maven Central release after Portal validation.

> **Upgrading from 3.1.0?** 3.2.0 adds automatic lease recovery, recovery backoff/jitter, lease
> namespaces, startup jitter, and stronger failure handling. Existing 3.1.0 lease integrations
> remain source-compatible.

> **Upgrading from 3.0.0?** 3.1.0 adds optional JDBC/Redis lease modules, fencing tokens, and
> operational callbacks. Existing JDBC lease tables are upgraded automatically when initialized;
> grant the application permission to add the `fencing_token` column. Deploy the new Redis module
> alongside existing instances gradually, then use fencing-aware downstream operations before
> relying on stale-worker protection.
> **Upgrading from 1.x?** 2.0.0 contains multiple breaking changes — read
> the 2.0.0 section of [CHANGELOG.md](CHANGELOG.md) first.

## Installation

Fetch the artifact from Maven Central.

Gradle (Kotlin DSL):
```kotlin
dependencies {
    implementation("io.github.dornol:idkit:4.0.0")
}
```

Gradle (Groovy):
```groovy
dependencies {
    implementation 'io.github.dornol:idkit:4.0.0'
}
```

Java:

```java
import io.github.dornol.idkit.IdKitGenerators;
import io.github.dornol.idkit.IdGenerator;

IdGenerator<Long> generator = IdKitGenerators.flake(
    workerId,
    datacenterId,
    42, // timestamp bits
    4,  // datacenter bits
    6   // worker bits
);

long id = generator.nextId();
```

The same Java-friendly factory also exposes the built-in string and UUID generators:

```java
import java.util.UUID;

IdGenerator<String> ulids = IdKitGenerators.ulid();
IdGenerator<String> nanoIds = IdKitGenerators.nanoId();
IdGenerator<UUID> uuidV7 = IdKitGenerators.uuidV7();
```

When a distributed worker lease is already acquired, use the lease-aware factory so ID
generation fails closed after lease loss:

```java
IdGenerator<Long> generator = IdKitGenerators.flake(
    lease,
    42,
    4,
    6
);
```

Maven:
```xml
<dependency>
  <groupId>io.github.dornol</groupId>
  <artifactId>idkit</artifactId>
  <version>4.0.0</version>
</dependency>
```

### Aligning several modules with the BOM

When you use more than one idkit module (for example the JDBC starter plus `idkit-jackson` and
`idkit-hibernate`), import `idkit-bom` once and leave the module versions out, so every idkit
artifact stays on the same release:

```kotlin
dependencies {
    implementation(platform("io.github.dornol:idkit-bom:<version>"))
    implementation("io.github.dornol:idkit-spring-boot-starter-jdbc")
    implementation("io.github.dornol:idkit-jackson")
    implementation("io.github.dornol:idkit-hibernate")
}
```

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.dornol</groupId>
      <artifactId>idkit-bom</artifactId>
      <version><!-- version --></version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

The BOM only manages idkit's own modules; third-party versions (Jackson, Hibernate, Lettuce,
Spring) stay under your build's or Spring Boot's dependency management.

### Java modules (JPMS)

Every idkit jar is an automatic module with a stable `Automatic-Module-Name`:

| Artifact | Module name |
|---|---|
| `idkit` | `io.github.dornol.idkit` |
| `idkit-jdbc` | `io.github.dornol.idkit.jdbc` |
| `idkit-r2dbc` | `io.github.dornol.idkit.r2dbc` |
| `idkit-redis` | `io.github.dornol.idkit.redis` |
| `idkit-jackson` | `io.github.dornol.idkit.jackson` |
| `idkit-hibernate` | `io.github.dornol.idkit.hibernate` |
| `idkit-spring-boot-autoconfigure` | `io.github.dornol.idkit.spring.boot.autoconfigure` |
| `idkit-spring-boot-starter-jdbc` | `io.github.dornol.idkit.spring.boot.starter.jdbc` |
| `idkit-spring-boot-starter-redis` | `io.github.dornol.idkit.spring.boot.starter.redis` |
| `idkit-spring-boot-starter-r2dbc` | `io.github.dornol.idkit.spring.boot.starter.r2dbc` |

```java
module com.example.app {
    requires io.github.dornol.idkit;
}
```

### Which generator should I use?

| Need | Recommended generator |
| --- | --- |
| Numeric, compact, time-sortable IDs | Snowflake or Flake |
| Standard UUID representation with time ordering | UUID v7 |
| String IDs with lexicographic time ordering | ULID |
| Short opaque public IDs | NanoID |
| Public API IDs that name their entity type, time-ordered | TypeID |
| Short URL-safe text for an existing Snowflake/Flake id | `LongIdEncoding` (below) |
| Worker IDs shared across application instances | JDBC/Redis lease module |

Use the local generators when each process can generate independently. Add a lease backend when
multiple processes share the same Snowflake/Flake worker-id space; ID generation itself remains
local after the lease is acquired.

### Spring Boot

For Spring Boot applications, use the backend-specific starter. Several starters may be present
at the same time; only the backend selected by `idkit.backend` is initialized.

JDBC:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit-spring-boot-starter-jdbc:4.0.0")
}
```

Redis:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit-spring-boot-starter-redis:4.0.0")
}
```

R2DBC (see [R2DBC worker leases](#r2dbc-worker-leases)):

```kotlin
dependencies {
    implementation("io.github.dornol:idkit-spring-boot-starter-r2dbc:<version>")
}
```

Configure one backend and inject `IdGenerator<Long>` into application services:

```yaml
idkit:
  backend: jdbc # jdbc, r2dbc, or redis
  # Optional when multiple services share one lease backend.
  # lease-namespace: service1
  worker-count: 32
  # Optional. Restrict this instance to one worker slot instead of automatic allocation.
  # worker-id: 3
  datacenter-id: 0
  owner: ${HOSTNAME:local}
  lease-ttl: 30s
  backend-operation-timeout: 5s
  # Optional. Defaults to lease-ttl / 3 (10s with the defaults above).
  # heartbeat-interval: 5s
  # Optional random delay before startup acquisition, useful for large fleets.
  startup-jitter: 0s
  acquisition-attempts: 3
  acquisition-retry-delay: 1s
  recovery:
    enabled: true
    retry-delay: 1s
    retry-jitter: 500ms
    max-retry-delay: 30s
  metrics:
    enabled: true
    prefix: idkit.lease
    generator-prefix: idkit.generator
  health:
    enabled: true
  generator:
    type: snowflake # snowflake or flake
    timestamp-bits: 41
    datacenter-id-bits: 5
    worker-id-bits: 5
    timestamp-divisor: 1
    epoch: 1970-01-01T00:00:00Z
  jdbc:
    auto-initialize: false
    validate-schema: false
    dialect: POSTGRESQL
    table-name: idkit_worker_lease
    clock-skew-allowance: 1s
    # Optional when the application has multiple DataSource beans.
    # data-source-bean-name: idkitDataSource
```

For Redis, set `idkit.backend: redis` and configure `idkit.redis.uri` and
`idkit.redis.key-prefix`. For JDBC, setting `auto-initialize: true` creates the lease table and
worker rows at startup. It defaults to `false`, which is safer for production environments where
schema changes are managed separately; enable it explicitly for local development or when the
application has the required DDL permissions. If the application has multiple JDBC data sources,
set `idkit.jdbc.data-source-bean-name` to the bean dedicated to lease storage. The Redis starter
creates an IDKit-specific client and connection from `idkit.redis.uri` even when the application
already has its own Redis client, so the lease store can run on a separate Redis instance or
cluster. The Redis module works with Lettuce 6.8 (Spring Boot 4.0's managed version) and 7.x.
`snowflake`
keeps the standard 41/5/5 layout, while `flake` applies the configured timestamp, datacenter,
worker, and sequence bit layout across the 64-bit ID. When Spring Boot Actuator is present,
`idkitHealthIndicator` reports the lease state; when Micrometer is present, lease lifecycle
counters and the active-lease gauge are registered automatically. Both integrations can be
disabled with `idkit.health.enabled: false` or `idkit.metrics.enabled: false`.
Automatic recovery adds `idkit.lease.recovery.attempted`, `.succeeded`, `.failed`, and `.active`
metrics when enabled.

The Spring Boot integration works in GraalVM native images without extra hints; CI builds the
consumer sample as a native image for both lease backends (see
[`samples/spring-boot-consumer`](samples/spring-boot-consumer/README.md)). As with any Spring AOT
build, properties that select auto-configurations (`idkit.backend`, `idkit.generator.type`, the
`*.enabled` switches) are fixed when the image is built. With `idkit-redis` on Java 25, add
`-H:+SharedArenaSupport` to the native build arguments: Lettuce's Netty frees direct buffers through
shared memory arenas, and some GraalVM releases otherwise hang on shutdown (see the sample's
`build.gradle.kts`).

Generators that idkit creates (Snowflake/Flake with a lease backend, UUID v7, ULID) also report
their [edge events](#edge-event-listener) to Micrometer, tagged `type=<idkit.generator.type>`:
`idkit.generator.clock.regressions`, `idkit.generator.clock.regression.drift` (milliseconds),
`idkit.generator.sequence.overflows`, and `idkit.generator.counter.borrows`. Rename them with
`idkit.metrics.generator-prefix`. Define your own `IdGeneratorListener` bean to replace the Micrometer
listener; `MicrometerIdGeneratorListener` can also be used directly outside auto-configuration.

Set `idkit.jdbc.validate-schema: true` when migrations create the table. This checks the fencing
column and expected worker rows without executing DDL. For migration tooling, call
`JdbcWorkerIdLeaseStore.migrationSql(workerCount, datacenterId)` to obtain dialect-specific
statements for review and application by Flyway, Liquibase, or an equivalent process.

A heartbeat that proves the lease now belongs to someone else invalidates it immediately.
Transient backend errors are tolerated until the last confirmed local deadline, so the number of
renewal attempts that fit within the TTL is what determines resilience: `heartbeat-interval`
overrides the default `lease-ttl / 3` and must be shorter than `lease-ttl`, otherwise startup is
rejected. Shorten it to tolerate more consecutive transient failures.
By default both backends renew at roughly one-third of the configured TTL; a successful renewal
resets the backend lease to the full TTL. If the scheduler is paused or the backend is unreachable until the
known local deadline, the lease is invalidated locally and ID generation stops.

`backend-operation-timeout` bounds Redis commands and JDBC lease statements. Configure the JDBC
`clock-skew-allowance` at least as large as the maximum clock difference between application
servers; it intentionally delays JDBC lease reuse to avoid overlapping owners. The heartbeat and
recovery loops use separate daemon executors so a blocked recovery acquisition cannot starve
heartbeats.

`acquisition-attempts` and `acquisition-retry-delay` apply only while the application is starting.
They allow a short database/Redis outage or a worker slot that is about to expire to recover without
immediately failing startup. Once a lease is lost after startup, ID generation remains fail-closed;
set `idkit.recovery.enabled: true` (the default) to periodically reacquire the lease and rebuild
the generator after the backend recovers. `idkit.recovery.retry-delay` controls that background
retry interval. During recovery, ID requests fail closed until a new lease is confirmed.
By default the starter leases the first available worker ID. Set `idkit.worker-id` to restrict
an instance to a specific worker slot; that same slot is used for recovery and startup fails if it
cannot be acquired after the configured retries. The value must be between `0` and
`worker-count - 1`.
When many instances share one backend, recovery retries use exponential backoff with jitter
(`retry-delay`, `retry-jitter`, and `max-retry-delay`) to avoid a synchronized reconnect storm.
`lease-namespace` isolates services sharing the same Redis key prefix or JDBC table; it does not
change the generated ID format, so it is appropriate when services have separate ID domains.
For large fleets, set `startup-jitter` (for example `5s`) to spread startup acquisition and
schema checks over time.
For Java callers, use `RecoveringLeasedIdGenerator.create(...)` with
`Supplier<WorkerIdLease>` and `Function<WorkerIdLease, IdGenerator<T>>` callbacks.
automatic reuse of the same worker identity is intentionally not performed.

## Quick start

Build and test locally:
```bash
# Windows
./gradlew.bat build
# macOS / Linux
./gradlew build

# Tests only
./gradlew.bat test  # Windows
./gradlew test      # macOS / Linux
```

All published modules target Java 17. The build uses a Java 17 toolchain (downloaded
automatically if missing) and runs on JDK 17 or newer, including JDK 25.

Public API compatibility is checked automatically during `check` via Kotlin ABI validation for
the core, `idkit-jdbc`, `idkit-redis`, `idkit-jackson`, `idkit-hibernate`, and
`idkit-spring-boot-autoconfigure` modules (reference
dumps live in each module's `api/` directory). When an intentional public API change is made,
review it and update the reference dumps with `./gradlew updateKotlinAbi`.

## Usage

### 1) Snowflake (`Long`)

Thread-safe; ids produced by the same instance are strictly increasing.

```kotlin
import io.github.dornol.idkit.flake.SnowflakeIdGenerator

fun main() {
    // workerId and datacenterId are Int in the range 0..31
    val gen = SnowflakeIdGenerator(workerId = 1, datacenterId = 2)

    val id: Long = gen.nextId()
    println("snowflake = $id")
}
```

Snowflake bit layout (fixed):
- `timestamp(41) | datacenterId(5) | workerId(5) | sequence(12)`
- Rolls over to the next millisecond when more than 4096 ids are requested within a single ms.
- Default epoch is UNIX epoch (`1970-01-01T00:00:00Z`). A custom epoch is supported:

```kotlin
import java.time.LocalDateTime
import java.time.ZoneId

val customEpoch = LocalDateTime.of(2020, 1, 1, 0, 0)
    .atZone(ZoneId.of("UTC")).toInstant()

val gen = SnowflakeIdGenerator(
    workerId = 0,
    datacenterId = 0,
    epochStart = customEpoch,
)
```

### 2) Flake (`Long`, customizable)

`FlakeIdGenerator` lets you tune the bit layout and timestamp resolution.

```kotlin
import io.github.dornol.idkit.flake.FlakeIdGenerator
import java.time.Instant

val gen = FlakeIdGenerator(
    timestampBits = 41,        // timestamp bits (>0)
    datacenterIdBits = 5,      // datacenter bits (1..5)
    workerIdBits = 5,          // worker bits (1..31)
    timestampDivisor = 1L,     // divide ms by this (e.g. 10 → 10 ms granularity)
    epochStart = Instant.EPOCH,
    datacenterId = 1,          // Int
    workerId = 1,              // Int
)
val id: Long = gen.nextId()
```

Constraints:
- `unused(1) + timestampBits + datacenterIdBits + workerIdBits <= 63`, with at least 1 bit left for sequence.
- A larger `timestampDivisor` widens the representable range at the cost of coarser resolution.
- The timestamp field stores `(now - epoch) / divisor` with full precision (fixed in 2.0.0).

### 3) ULID (`String`)

Generates 26-character [ULIDs](https://github.com/ulid/spec) encoded in Crockford's Base32.

```kotlin
import io.github.dornol.idkit.ulid.UlidIdGenerator

fun main() {
    val gen = UlidIdGenerator()
    val ulid: String = gen.nextId()
    println("ulid = $ulid") // e.g. 01HV8B2YJ4M2N3X4Y5Z6ABCDEF
}
```

Layout:
- First 10 chars: 48-bit Unix-epoch-ms timestamp
- Last 16 chars: 80-bit randomness

Guarantees:
- **Monotonic within a millisecond**: the 80-bit randomness is incremented by 1 for the second and subsequent ULIDs emitted in the same ms, so the strings compare lexicographically in generation order.
- **Clock regression**: if the system clock moves backwards, the previously held timestamp is reused and the randomness continues to increment, preserving monotonicity.
- **Overflow**: exhausting the 80-bit randomness within a single ms (~1.2 × 10²⁴ ids) throws `IllegalStateException`. Practically unreachable.
- Thread-safe via `@Synchronized`.

### 4) NanoID (`String`)

Generates compact, URL-safe, **random** (non-time-ordered) strings. Good for public identifiers — short URLs, session tokens, invite codes — where the id should leak no timing information and should be hard to guess.

```kotlin
import io.github.dornol.idkit.nanoid.NanoIdGenerator

fun main() {
    val gen = NanoIdGenerator()               // 21-char URL-safe id
    val id: String = gen.nextId()             // e.g. "V1StGXR8_Z5jdHi6B-myT"
    println(id)

    // Custom size / alphabet
    val short = NanoIdGenerator(size = 10)
    val digits = NanoIdGenerator(size = 6, alphabet = "0123456789")
}
```

Defaults:
- Size: 21 chars
- Alphabet: 64 URL-safe chars (`A-Z`, `a-z`, `0-9`, `_`, `-`)
- Collision profile: ~2¹²² possible ids (≈ UUID v4 level)
- Random source: `java.security.SecureRandom` (thread-safe)

Notes:
- **Not time-ordered.** If you need lexicographic order by time, use ULID or UUID v7 instead.
- Duplicate characters in a custom `alphabet` bias the output; pass a deduplicated string.

### 5) UUID v7 (`java.util.UUID`)

Generates RFC 9562 UUID v7 values with `version = 7` and `variant = 0b10`.

```kotlin
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import java.util.UUID

fun main() {
    val gen = UuidV7IdGenerator()
    val u: UUID = gen.nextId()
    println("uuid7 = $u")
}
```

Monotonicity (since 2.0.0):
- By default, the 12-bit `rand_a` region is repurposed as a **fixed-length dedicated monotonic counter** (RFC 9562 Method 1).
- `(timestamp:52 | counter:12)` is packed into a single `AtomicLong` and updated atomically via CAS.
- When the counter overflows within the same millisecond, the timestamp is borrowed 1 ms forward and the counter resets to 0. Once the real clock catches up, the stored timestamp realigns naturally.
- As a result, UUIDs produced by the same generator are **strictly increasing** when compared by `mostSignificantBits` — friendly to database index locality.
- Set `counterMode = UuidV7CounterMode.RANDOM` to populate `rand_a` randomly. This preserves UUID v7 validity and uniqueness characteristics, but does not guarantee ordering within one millisecond.

For Java callers, the same choice is available through the factory:

```java
UuidV7IdGenerator generator = IdKitGenerators.uuidV7(UuidV7CounterMode.RANDOM);
```

With Spring Boot:

```yaml
idkit:
  generator:
    type: UUID_V7
    uuid-v7-counter-mode: RANDOM # default: MONOTONIC
```

### 6) TypeID (`String`)

```kotlin
import io.github.dornol.idkit.typeid.TypeIdGenerator
import io.github.dornol.idkit.typeid.TypeIdParser

val users = TypeIdGenerator("user")
val id = users.nextId()                  // "user_01h455vb4pex5vsknk084sn02q"

TypeIdParser.prefixOf(id)                // "user"
TypeIdParser.uuidOf(id)                  // java.util.UUID (v7)
TypeIdParser.timestampOf(id)             // Instant of the UUID v7
TypeIdParser.isValid(id)                 // never throws
TypeIdParser.encode("user", uuid)        // any UUID, e.g. one already stored in the database
TypeIdParser.minIdAt("user", from)       // time-range bounds, like the other parsers
```

Follows [TypeID spec](https://github.com/jetify-com/typeid) v0.3: the prefix is up to 63 characters
of `a-z` and `_`, starting and ending with a letter (an empty prefix gives a bare 26-character
suffix); the suffix is the UUID in lowercase Crockford Base32 and must be lowercase. Ids with the
same prefix sort lexicographically in creation order. A common pattern is to store the UUID in a
`uuid` column (`TypeIdParser.uuidOf`) and expose the TypeID in the API (`TypeIdParser.encode`).
Pass any `IdGenerator<UUID>` as the second constructor argument to change the UUID source. From Java:
`IdKitGenerators.typeId("user")`.

### Typed ids

Give each entity its own id type so a `UserId` cannot be passed where an `OrderId` is expected.
`map` wraps the ids of any generator, and `TypeIdType` ties a TypeID prefix to a wrapper type:

```kotlin
@JvmInline value class OrderId(val value: Long)
@JvmInline value class UserId(val value: String)

val orderIds: IdGenerator<OrderId> = SnowflakeIdGenerator(workerId = 1, datacenterId = 1).map(::OrderId)

object UserIds : TypeIdType<UserId>("user", ::UserId)

val userId: UserId = UserIds.nextId()        // UserId(value=user_01h455vb4pex5vsknk084sn02q)
UserIds.parse(request.userId)                // throws for "order_..." or a malformed TypeID
UserIds.isValid(text)                        // never throws
UserIds.fromUuid(uuidFromTheDatabase)
```

Both keep the source generator's batching for `nextIds`. From Java, use records:
`snowflake.map(OrderId::new)`, `new TypeIdType<>("user", UserId::new)`.

## Parsers

Each time-ordered generator has a matching parser that recovers the embedded metadata — useful for log correlation, incident triage, and debugging.

UUID v7 fields can be decoded together:

```kotlin
val parts = UuidV7Parser.decompose(uuid)
parts.timestamp  // Instant
parts.counter    // 12-bit monotonic counter
parts.randomBits // 62-bit rand_b field
```

For Java callers, the common Snowflake configuration is also available through
`SnowflakeIdGenerator.create(workerId, datacenterId)`.

### Time-range queries

Time-ordered ids double as a creation-time index. `minIdAt` / `maxIdAt` turn an `Instant` into the
smallest and largest id any generator with that layout can emit in the containing millisecond (or
time slice), so "rows created in this window" becomes a primary-key range scan:

```kotlin
val parser = FlakeIdParser.of(snowflake)            // same layout, divisor, and epoch
val from = Instant.parse("2026-12-01T00:00:00Z")
val to = Instant.parse("2026-12-02T00:00:00Z")

// half-open [from, to)
jdbc.query("SELECT * FROM orders WHERE id >= ? AND id < ?", parser.minIdAt(from), parser.minIdAt(to))
// inclusive [from, to]
jdbc.query("SELECT * FROM orders WHERE id BETWEEN ? AND ?", parser.minIdAt(from), parser.maxIdAt(to))

UlidParser.minIdAt(from)     // "01JE..." + "0000000000000000"
UuidV7Parser.maxIdAt(to)     // xxxxxxxx-xxxx-7fff-bfff-ffffffffffff
```

- Bounds are slice-granular: with `timestampDivisor > 1` the whole slice containing the instant is
  included. Sub-millisecond precision is truncated.
- Ids carry the generator's internal timestamp, which can run slightly ahead of the wall clock
  (a borrowed Snowflake slice, or a clock regression absorbed by any generator), so an id created
  just before a bound may land just after it.
- ULID bounds compare correctly against the canonical uppercase form under a binary collation.
  UUID v7 bounds assume byte-order comparison (PostgreSQL `uuid`, `BINARY(16)`); SQL Server's
  `uniqueidentifier` sorts differently.
- Instants before the layout's epoch or beyond its last representable timestamp throw
  `IllegalArgumentException`.

### Distributed worker identity

`WorkerIdLeaseStore` provides a storage-neutral contract for reserving worker/datacenter IDs.
Applications can implement it with Redis, a database, or a Kubernetes coordination service
without adding that infrastructure as a core idkit dependency. Use `WorkerIdLeases.acquire(...)`
to validate settings and fail fast on an identity collision.

For Lettuce-based Redis integration, add the optional module:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit:4.0.0")
    implementation("io.github.dornol:idkit-redis:4.0.0")
    implementation("io.lettuce:lettuce-core:7.6.0.RELEASE")
}
```

`RedisWorkerIdLeaseStore` reserves an identity once at startup and refreshes it in a background
heartbeat. It does not access Redis for each generated ID. If the heartbeat fails, wrap the local
generator in `LeasedIdGenerator`; subsequent calls then fail closed until the application obtains
a new lease.

Example:

```kotlin
val client = RedisClient.create("redis://localhost:6379")
val connection = client.connect()
val scheduler = Executors.newSingleThreadScheduledExecutor()
val leases = RedisWorkerIdLeaseStore(connection.sync(), scheduler)
val lease = leases.acquireAny(workerCount = 32, owner = hostname)

val generator = LeasedIdGenerator(
    SnowflakeIdGenerator(
        workerId = lease.workerId,
        datacenterId = lease.datacenterId,
    ),
    lease,
)

try {
    val id = generator.nextId()
} finally {
    lease.close()
    scheduler.shutdown()
    connection.close()
    client.shutdown()
}
```

If a heartbeat fails because the backend connection is temporarily unavailable, the last
confirmed local TTL remains usable; ID generation stops when that deadline expires. A definitive
ownership-loss response invalidates the lease immediately. Once the lease is
invalidated, `LeasedIdGenerator` refuses subsequent ID requests. Applications should treat that
exception as a process health failure and obtain a new lease after recovery.

### Fencing downstream operations

Lease fencing tokens protect downstream resources from delayed work by an old owner. A downstream
adapter must compare tokens atomically; the included in-memory validator is suitable only within a
single JVM:

```kotlin
val validator = InMemoryFencingTokenValidator()
validator.requireNewer("orders-writer", lease.fencingToken)
// Apply the side effect only after the token is accepted.
```

For multiple processes, use the durable adapters. `JdbcFencingTokenValidator.initialize()` creates
its resource table, while `RedisFencingTokenValidator` uses an atomic Lua compare-and-set:

```kotlin
val validator = JdbcFencingTokenValidator(dataSource)
validator.initialize()
validator.requireNewer("orders-writer", lease.fencingToken)
```

Both adapters reject a lower or equal token, so a delayed worker cannot overwrite a newer owner.

Migration checklist for 3.1.0:

- Run `initialize()` during deployment with DDL permission, or pre-create the JDBC
  `fencing_token` column and validator table through your normal migration tool.
- Keep the same Redis `keyPrefix` across instances during a rolling deployment.
- Use `JdbcFencedOperationExecutor` or `RedisFencedScriptExecutor` for protected side effects;
  a standalone `requireNewer()` call followed by an unrelated write is not atomic.
- Treat `REJECTED_STALE` as a worker shutdown/recovery signal, not as a retry with the same token.

For true atomic protection, use `JdbcFencedOperationExecutor.executeWithConnection(...)` and run
the side effect with its supplied transaction connection. For Redis, use
`RedisFencedScriptExecutor` and perform the side effect inside the supplied Lua operation script
(do not add a Lua `return`);
ordinary code executed after a separate token check still has a race window.

For operations, `RedisWorkerIdLeaseStore.inspect(workerId, datacenterId)` returns the owner name,
non-reversible token fingerprint, held state, and remaining Redis TTL. Configure `RedisLeaseFailureListener` for a single
callback when heartbeat renewal fails or the lease is lost. Calling `close()` on the store releases
all leases it owns, and `MicrometerRedisLeaseMetrics` can expose lifecycle counters and the active
lease gauge when `micrometer-core` is present.

### JDBC worker leases

For environments that already have a relational database, use the optional `idkit-jdbc` module:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit:4.0.0")
    implementation("io.github.dornol:idkit-jdbc:4.0.0")
    runtimeOnly("org.postgresql:postgresql:42.7.7") // or the JDBC driver for MySQL, MariaDB, SQL Server, or Oracle
}
```

The lease store uses a transaction and row lock. Call `initialize(workerCount, datacenterId)` once
to create the worker slots, or use `acquireAny(...)`, which initializes them automatically. The
JDBC connection is used only for acquisition, heartbeat, and release; ID generation remains local.
Built-in dialects are available for PostgreSQL, MySQL, MariaDB, Microsoft SQL Server, and Oracle:

```kotlin
JdbcLeaseDialect.POSTGRESQL
JdbcLeaseDialect.MYSQL       // MySQL
JdbcLeaseDialect.MARIADB    // MariaDB
JdbcLeaseDialect.MSSQL      // SQL Server row-lock hints
JdbcLeaseDialect.ORACLE     // Oracle MERGE and DDL handling
```

For operations, `JdbcWorkerIdLeaseStore.inspect(workerId, datacenterId)` returns a point-in-time
`JdbcLeaseStatus` with ownership, expiration, held state, and remaining TTL. Status snapshots expose
the owner name and a non-reversible token fingerprint, never the raw lease token. Configure
`JdbcLeaseFailureListener` to receive a single callback when a heartbeat fails or the lease row is
lost; the lease then becomes invalid and `LeasedIdGenerator` fails closed. Each acquired lease also
has a monotonically increasing `fencingToken` for rejecting stale workers in downstream systems.

Calling `JdbcWorkerIdLeaseStore.close()` releases every lease acquired from that store, which is
useful from an application shutdown hook. For Micrometer users, pass `MicrometerJdbcLeaseMetrics`
as the `metrics` option to expose acquired, failed, heartbeat, released, and active-lease meters.

### R2DBC worker leases

Reactive applications without a JDBC driver can lease worker identities through R2DBC with
`idkit-r2dbc`. It uses the same table as `idkit-jdbc`, so the two stores are interchangeable:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit-r2dbc:<version>")
    runtimeOnly("org.postgresql:r2dbc-postgresql") // or io.asyncer:r2dbc-mysql, org.mariadb:r2dbc-mariadb, ...
    runtimeOnly("io.r2dbc:r2dbc-pool") // see below; already included by spring-boot-starter-data-r2dbc
}
```

```kotlin
val store = R2dbcWorkerIdLeaseStore(connectionFactory, scheduler, R2dbcLeaseDialect.POSTGRESQL)
val lease = store.acquireAny(workerCount = 32, owner = "orders-1")
val generator = LeasedIdGenerator(SnowflakeIdGenerator(lease.workerId, lease.datacenterId), lease)
```

- Run the store on a pooled `ConnectionFactory`. A driver's factory opens and authenticates a new
  connection on every `create()`, so without a pool every heartbeat and every fenced operation pays
  for a connection, which SQL Server and Oracle in particular throttle under load. With
  `spring-boot-starter-data-r2dbc`, Boot's auto-configured `ConnectionFactory` is already pooled
  (`spring.r2dbc.pool.*`); `spring-boot-starter-r2dbc` alone needs `runtimeOnly("io.r2dbc:r2dbc-pool")`.
  Boot only pools the factory it creates: a `ConnectionFactory` you define yourself, such as a
  dedicated one named by `idkit.r2dbc.connection-factory-bean-name`, is not pooled unless you wrap
  it. idkit logs a warning at startup when the factory it uses is not pooled. When wrapping, keep
  `maxAcquireTime` below `operationTimeout`, so a pool exhausted by the application fails with a
  clear pool error:

  ```kotlin
  val pool = ConnectionPool(
      ConnectionPoolConfiguration.builder(ConnectionFactories.get("r2dbc:postgresql://..."))
          .maxSize(10)
          .maxAcquireTime(Duration.ofSeconds(3))
          .build(),
  )
  val store = R2dbcWorkerIdLeaseStore(pool, scheduler, R2dbcLeaseDialect.POSTGRESQL)
  ```
- Dialects: `POSTGRESQL`, `MYSQL`, `MARIADB`, `MSSQL`, `ORACLE`. `inspect`, `validateSchema`,
  `migrationSql`, `R2dbcLeaseFailureListener`, and `MicrometerR2dbcLeaseMetrics` mirror their JDBC
  counterparts.
- `WorkerIdLeaseStore` is a blocking contract, so the store blocks for at most `operationTimeout`
  per database round trip. idkit only calls it at startup and on its own heartbeat thread; never
  call it from a reactive pipeline or an event-loop thread, where Reactor rejects blocking calls.
  ID generation itself never touches the database.
- With Spring Boot, set `idkit.backend: r2dbc`. The application's `ConnectionFactory` is used
  (or the bean named by `idkit.r2dbc.connection-factory-bean-name`); `idkit.r2dbc.*` mirrors
  `idkit.jdbc.*` (`auto-initialize`, `validate-schema`, `dialect`, `table-name`,
  `clock-skew-allowance`), and metrics are published as `idkit.lease.r2dbc.lease.*`. Spring Boot
  backs `DataSourceAutoConfiguration` off when a `ConnectionFactory` exists, so an application that
  also uses JDBC/JPA must define its `DataSource` itself. For a GraalVM native image, set some
  `spring.r2dbc.url` at AOT time as well: Boot only registers its `R2dbcConnectionDetails` when the
  property is present, and AOT fixes that decision at build time.

Fencing over R2DBC is non-blocking, for use in request paths:

```kotlin
val executor = R2dbcFencedOperationExecutor(connectionFactory, R2dbcLeaseDialect.POSTGRESQL)
executor.initialize()

executor.executeWithConnection("order-42", lease.fencingToken) { connection ->
    connection.createStatement("UPDATE orders SET status = 'PAID' WHERE id = 42").execute()
}   // Mono<FencedOperationResult>: APPLIED, or REJECTED_STALE without running the update
```

The token advance and the side effect share one transaction; `Result`s the side effect emits are
consumed before the commit. `R2dbcFencingTokenValidator` offers `acceptAsync` / `currentAsync`.
Both also implement the blocking `FencedOperationExecutor` / `FencingTokenValidator` contracts and
use the same tables as their JDBC counterparts.

### Flake / Snowflake

```kotlin
import io.github.dornol.idkit.flake.FlakeIdParser
import io.github.dornol.idkit.flake.SnowflakeIdGenerator

val gen = SnowflakeIdGenerator(workerId = 7, datacenterId = 13)
val id = gen.nextId()

// Convenience: mirror an existing generator's layout
val parser = FlakeIdParser.of(gen)
val parts = parser.decompose(id)
// FlakeComponents(timestamp=Instant, datacenterId=13, workerId=7, sequence=…)

parser.timestampOf(id)   // Instant
parser.workerOf(id)      // 7
parser.datacenterOf(id)  // 13
parser.sequenceOf(id)    // sequence counter within the slice
```

For cross-service parsing — where the generator lives elsewhere — construct the parser with the same layout instead of calling `.of(...)`.

### ULID

```kotlin
import io.github.dornol.idkit.ulid.UlidParser

val ulid = "01HV8B2YJ4M2N3X4Y5Z6ABCDEF"
UlidParser.timestampOf(ulid)    // Instant
UlidParser.toBytes(ulid)        // 16-byte big-endian binary form
UlidParser.fromBytes(bytes16)   // re-encode binary back to the 26-char string
UlidParser.isValid(ulid)        // cheap pre-check; never throws
UlidParser.toUuid(ulid)         // java.util.UUID with the same 128 bits
UlidParser.fromUuid(uuid)       // back to the canonical 26-char string
```

`toUuid` / `fromUuid` let you keep ULIDs in a native `uuid` column (16 bytes instead of a
26-character string) and show them as ULIDs at the edges. The result is a 128-bit container, not
an RFC 9562 UUID (its version/variant bits hold ULID randomness). PostgreSQL compares `uuid` values
as unsigned bytes, so the column keeps ULID order and `toUuid(UlidParser.minIdAt(from))` works as a
range bound; `UUID.compareTo` (signed) and SQL Server `uniqueidentifier` do not preserve that order.
A UUID v7 passed to `fromUuid` keeps its timestamp, since both formats start with the same 48-bit
millisecond field.

### UUID v7

```kotlin
import io.github.dornol.idkit.uuidv7.UuidV7Parser

UuidV7Parser.timestampOf(uuid)     // Instant — throws if the UUID is not a v7
UuidV7Parser.rawTimestampOf(uuid)  // Long — no version check, takes the top 48 bits as-is
```

NanoID deliberately has no parser: it is not time-ordered and carries no recoverable metadata.

## Worker ID auto-assignment

Running Snowflake/Flake in a distributed deployment requires a unique `workerId` per node. Rather than hand-wiring this into each pod, derive it from runtime context:

```kotlin
import io.github.dornol.idkit.worker.WorkerIdSource
import io.github.dornol.idkit.flake.SnowflakeIdGenerator

// Kubernetes StatefulSet: hostname like "api-server-3" → ordinal 3
val workerId = WorkerIdSource.fromPodOrdinal() // 5 bits by default, matching Snowflake
    ?: WorkerIdSource.fromEnv("WORKER_ID")

val gen = SnowflakeIdGenerator(
    workerId = workerId,
    datacenterId = WorkerIdSource.fromEnv("DC_ID", env = System.getenv()),
)
```

Available strategies:
- `hash(value, bits)` / `fromHostname(bits)` — stable `String.hashCode` of any identifier
- `parseOrdinal(hostname, bits)` / `fromPodOrdinal(bits)` — Kubernetes StatefulSet ordinal (throws if the ordinal does not fit in `bits` instead of masking it into a collision)
- `fromEnv(name, env)` — explicit environment variable
- `fromNetworkInterface(bits)` — derived from the first non-loopback MAC address

`bits` defaults to `WorkerIdSource.DEFAULT_BITS` (5), the Snowflake worker-id width, so default
results fit `SnowflakeIdGenerator` directly. Pass your layout's `workerIdBits` for custom Flake
generators.

`fromPodOrdinal()` returns `null` outside Kubernetes, so the fallback chain above also works on
hosts whose names merely end in digits (for example EC2's `ip-10-0-1-245`). Inside Kubernetes an
ordinal that does not fit in `bits` throws rather than colliding with another pod.

Hash-based strategies (`hash`, `fromHostname`, `fromNetworkInterface`) are **not unique**: with the
default 32 values, two hosts share a worker id with more than 50% probability at around 7 hosts.
Use them only for very small fleets; otherwise prefer a distributed lease, `fromPodOrdinal`, or an
explicitly assigned `fromEnv` value.

The pure functions (`hash`, `parseOrdinal`, `fromEnv(..., env = ...)`) take their source as an argument, so deterministic tests can exercise the exact same logic without touching the JVM's environment.

## Clock injection

Every time-ordered generator accepts an optional `java.time.Clock`. Inject a fake clock for deterministic tests, a `Clock.fixed(...)` for snapshot tests, or a custom clock for offset/drift scenarios — no subclassing required.

```kotlin
import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.github.dornol.idkit.testing.TestClock
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

// Fake clock that advances on demand
val clock = TestClock(Instant.parse("2024-01-15T00:00:00Z"))
val gen = SnowflakeIdGenerator(workerId = 1, datacenterId = 2, clock = clock)
val id1 = gen.nextId()
clock.advance(Duration.ofSeconds(5))
val id2 = gen.nextId()          // timestamp field is 5s ahead of id1

// Any java.time.Clock works — TestClock is just one option
val fixed: Clock = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC)
val snapshotGen = SnowflakeIdGenerator(workerId = 0, datacenterId = 0, clock = fixed)
```

The older `currentEpochMillis()` protected seam is still there for backward compatibility — existing tests that subclass the generator keep working.

## Testing

The `io.github.dornol.idkit.testing` package provides `TestClock` (now a `java.time.Clock` subtype) and matching generator factories.

```kotlin
import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.testing.deterministicUlidIdGenerator
import io.github.dornol.idkit.testing.testSnowflakeIdGenerator
import java.time.Duration
import java.time.Instant

// Preferred (since 2.3.0): pass TestClock straight to the generator
val clock = TestClock(Instant.parse("2024-01-15T00:00:00Z"))
val snowflake = testSnowflakeIdGenerator(clock, workerId = 1, datacenterId = 2)
val id1 = snowflake.nextId()
clock.advance(Duration.ofSeconds(5))
val id2 = snowflake.nextId()        // timestamp portion is 5s ahead

// Byte-identical reproducible ULIDs (deterministic clock + zero randomness seed)
val ulid = deterministicUlidIdGenerator(clock)
val snapshot = List(5) { ulid.nextId() }   // always the same 5 strings
```

Companion factories: `testSnowflakeIdGenerator`, `testFlakeIdGenerator`, `testUlidIdGenerator`, `testUuidV7IdGenerator`, `deterministicUlidIdGenerator`.

## Edge-event listener

Install an optional `IdGeneratorListener` to observe rare, operationally-significant events. The default is `IdGeneratorListener.NOOP`, so generators with no listener pay zero cost.

The core module intentionally does **not** take a dependency on Micrometer / OpenTelemetry / any metrics facade (Spring Boot users get Micrometer meters automatically, see [Spring Boot](#spring-boot)). Wire your own in ~5 lines:

```kotlin
import io.github.dornol.idkit.IdGeneratorListener
import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.micrometer.core.instrument.MeterRegistry

val listener = object : IdGeneratorListener {
    private val regressions = meterRegistry.counter("idkit.clock.regression")
    private val overflows   = meterRegistry.counter("idkit.sequence.overflow")
    override fun onClockRegression(driftMillis: Long) { regressions.increment() }
    override fun onSequenceOverflow() { overflows.increment() }
}
val gen = SnowflakeIdGenerator(workerId = 1, datacenterId = 2, listener = listener)
```

Events:
- `onClockRegression(driftMillis)` — wall clock moved backwards. Flake/Snowflake fire this whether the regression is absorbed under the tolerance budget or is large enough to trigger `ClockMovedBackwardsException`; ULID/UUID v7 fire on strict-backwards observations (same-ms re-entry is NOT reported). Filter by `driftMillis` if you only want fatal regressions.
- `onSequenceOverflow()` — Flake/Snowflake only. Sequence bits for the current timestamp slice are exhausted. In strict mode (`clockRegressionTolerance = Duration.ZERO`) the generator busy-waits for the next slice; in tolerant mode (default) it borrows one slice ahead. Sustained firing indicates throughput > 4,096 ids/ms on a default Snowflake.
- `onCounterBorrow()` — UUID v7 only. The 12-bit monotonic counter overflowed within one ms and the embedded timestamp was advanced 1 ms ahead of the wall clock.

There is intentionally **no `onIdGenerated` callback** — it would fire millions of times per second on the hot path. Counters for "ids generated" belong at the downstream request / insert layer.

## Common interface

All generators implement `IdGenerator<T>`.

```kotlin
interface IdGenerator<T> {
    fun nextId(): T
    fun nextIds(count: Int): List<T>   // since 2.3.0
}
```

`nextIds(count)` is useful for batch workloads (e.g., pre-allocating ids for a bulk SQL insert). For generators backed by `@Synchronized` (Snowflake/Flake/ULID), the overridden implementation holds the monitor once for the whole batch — noticeably cheaper than a `List(N) { gen.nextId() }` loop under contention. UUID v7 and NanoID fall back to the default implementation because their internal strategies (CAS, per-thread RNG) are not lock-based.

```kotlin
val ids: List<Long> = snowflakeGen.nextIds(1_000)
```

## Bean Validation (optional)

`jakarta.validation-api` is declared as a `compileOnly` dependency — the annotations are available if your runtime pulls in a Jakarta Validation engine (Spring Boot, Quarkus, Hibernate Validator), otherwise they add nothing to your classpath.

```kotlin
import io.github.dornol.idkit.validation.ValidUlid
import io.github.dornol.idkit.validation.ValidUuidV7
import java.util.UUID

data class CreateOrderRequest(
    @field:ValidUlid val orderId: String,
    @field:ValidUuidV7 val customerId: UUID,
    @field:ValidUuidV7 val correlationId: String?,   // also works on textual UUIDs
)
```

- `@ValidUlid` — checks the value is a 26-character Crockford Base32 encoded ULID.
- `@ValidUuidV7` — checks the value is a UUID (or UUID string) with `version() == 7`.
- `@ValidTypeId` — checks the value is a TypeID (spec v0.3). `prefixes = ["user"]` also requires one
  of the listed prefixes; add `""` to the list to allow a TypeID without a prefix.
- `@ValidNanoId` — checks the length and alphabet. The defaults match `NanoIdGenerator()`; pass
  `size` / `alphabet` to mirror a customized generator, e.g. `@ValidNanoId(size = 12)`.
- `null` is accepted by all of them; compose with `@NotNull` if you need to reject it.

```kotlin
data class InviteRequest(
    @field:ValidTypeId(prefixes = ["user"]) val inviteeId: String,
    @field:ValidNanoId(size = 12) val shareCode: String,
)
```

## Short text for Long ids (`LongIdEncoding`)

`LongIdEncoding` turns a `Long` id into a short fixed-width string and back, for URLs and other
public places where 19 decimal digits are unwieldy:

```kotlin
import io.github.dornol.idkit.encoding.LongIdEncoding

val id = 1849239127311806464L
LongIdEncoding.BASE62.encode(id)                 // "2CbX9r519d2"   (11 chars, 0-9A-Za-z)
LongIdEncoding.CROCKFORD_BASE32.encode(id)       // "1KAEH6142RW00" (13 chars, ULID alphabet)
LongIdEncoding.BASE62.decode("2CbX9r519d2")      // 1849239127311806464
LongIdEncoding.BASE62.isValid("not-an-id")       // false
```

- Every `Long` round-trips (the 64 bits are encoded unsigned, so negative values work too).
- Fixed width plus an ASCII-ordered alphabet: for non-negative ids, which includes every Flake and
  Snowflake id, the strings sort in numeric order. `BASE62` is case-sensitive, so that holds only
  under a binary collation; `CROCKFORD_BASE32` decodes either case and avoids `I`, `L`, `O`, `U`.
- It is an encoding, not encryption: anyone can decode it and read a Flake id's timestamp.

### Spring MVC / WebFlux binding

With Spring Boot, `@EncodedId` makes a `Long` controller parameter accept the encoded form, and a
`TypeIdComponents` parameter accepts a TypeID string:

```kotlin
@GetMapping("/orders/{id}")
fun order(@PathVariable @EncodedId id: Long): Order = orders.find(id)            // /orders/2CbX9r519d2

@GetMapping("/invoices/{id}")
fun invoice(@PathVariable @EncodedId(LongIdEncoding.CROCKFORD_BASE32) id: Long) = ...

@GetMapping("/users/{id}")
fun user(@PathVariable id: TypeIdComponents): User = users.find(id.uuid)        // /users/user_01h455vb4pex5vsknk084sn02q

@GetMapping("/members/{id}")
fun member(@PathVariable @ValidTypeId(prefixes = ["user"]) id: String) = ...      // 400 for other prefixes
```

- A malformed value answers `400 Bad Request`.
- Spring's data binder retries a failed conversion with its default number conversion, so a
  decimal id that is not a valid encoding still binds as decimal. The encoding is for shorter URLs,
  not for hiding ids.
- `idkit.web.enabled: false` turns the registration off. Outside Boot, call
  `IdKitFormatters.register(formatterRegistry)` (from `idkit-spring-boot-autoconfigure`).

## JSON: Long ids for JavaScript clients (`idkit-jackson`)

Snowflake ids exceed `2^53 - 1`, the largest integer a JavaScript number holds exactly, so a browser
reading `{"id": 1846082910928265217}` gets `1846082910928265200`. The Jackson module writes
annotated ids as strings and reads them back from strings or numbers:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit-jackson:<version>")
}
```

```kotlin
class OrderDto(
    @field:JsonStringId val id: Long,              // "1846082910928265217"
    @field:JsonStringId val relatedIds: List<Long>, // ["1846...", "1846..."]
    val quantity: Long,                             // 3 (unchanged)
)

val mapper = JsonMapper.builder().addModule(IdKitJacksonModule()).build()
```

- Works on `Long`/`long`, `long[]`, and collections, object arrays, or map values of `Long`.
  Annotating any other type fails when Jackson builds the serializer.
- Reading accepts a JSON integer or a canonical decimal string (`"123"`, `"-5"`) even when scalar
  coercion is disabled, and rejects floats, blanks, `+`, leading zeros, and out-of-range values.
- `IdKitJacksonModule(allLongsAsStrings = true)` applies the same representation to every `Long`.
- With Spring Boot it is registered automatically; set `idkit.jackson.all-longs-as-strings: true`
  for the global mode or `idkit.jackson.enabled: false` to opt out. Elsewhere add it explicitly:
  it is intentionally not picked up by `findAndAddModules()`, which Spring Boot 4 calls by default
  and which would otherwise override `idkit.jackson.enabled: false`.
- Targets Jackson 3 (`tools.jackson`, Java 17).

## JPA / Hibernate identifiers (`idkit-hibernate`)

`@IdKitGenerated` fills an entity id from an idkit generator on `persist`, sharing the
application's generator (and worker lease) instead of creating one per entity:

```kotlin
dependencies {
    implementation("io.github.dornol:idkit-hibernate:<version>")
}
```

```kotlin
@Entity
class Order {
    @Id @IdKitGenerated
    var id: Long? = null
}

@Entity
class Invoice {
    @Id @IdKitGenerated("invoiceIds")   // a named generator
    var id: Long? = null
}
```

With Spring Boot nothing else is needed: the unique (or `@Primary`) `IdGenerator` bean is the
default, and every `IdGenerator` bean is selectable by bean name. Without Spring, pass the
generators as Hibernate settings:

```kotlin
StandardServiceRegistryBuilder()
    .applySettings(IdKitHibernate.settings(snowflake, mapOf("invoiceIds" to invoiceIds)))
```

- The id type must match the generator: `Long`/`long` for Snowflake/Flake, `UUID` for UUID v7,
  `String` for ULID/NanoID. Mismatches and unknown names fail when the `SessionFactory` starts
  (generically typed wrappers such as `RecoveringLeasedIdGenerator` are checked on insert).
- A generator that fails closed (lost lease) aborts the insert with
  `IdentifierGenerationException`, keeping the original exception as its cause.
- Supports Hibernate 6.6 and 7.x (Spring Boot 4 uses 7.x); `hibernate-core` is not pulled in
  transitively. `idkit.hibernate.enabled: false` disables the Spring integration.

## Behavior and caveats

### Thread safety
- **Snowflake / Flake / ULID**: `nextId()` is `@Synchronized`.
- **UUID v7**: uses an internal `AtomicLong` with CAS.
- **NanoID**: relies on a thread-safe `SecureRandom` (serialized per JDK contract).

### Clock regression (`System.currentTimeMillis()` returns a value smaller than the last observation)
- **Snowflake / Flake** (since 3.0.0): absorb regressions up to `clockRegressionTolerance` (default `Duration.ofMillis(10)`) by pinning the internal timestamp to the last-emitted value. Regressions beyond the budget throw `ClockMovedBackwardsException` (extends `IllegalStateException`). The internal state is not mutated before a throw, so the same instance is usable once the clock recovers.
  ```kotlin
  // Default: small NTP slews / container jitter are absorbed; large steps still throw.
  val gen = SnowflakeIdGenerator(workerId = 1, datacenterId = 2)

  try {
      val id = gen.nextId()
  } catch (e: ClockMovedBackwardsException) {
      // e.driftAmount tells you how far the clock moved back — back off and retry,
      // or alert ops.
  }

  // Opt into the pre-3.0.0 fail-fast behaviour if you want every backwards tick surfaced:
  val strict = SnowflakeIdGenerator(
      workerId = 1,
      datacenterId = 2,
      clockRegressionTolerance = Duration.ZERO,
  )
  ```
- **UUID v7 / ULID**: keep the previously observed timestamp and increment the counter/randomness to preserve monotonicity. No drift cap — these generators never throw on regression.

### Timestamp exhaustion
The `timestampBits` field of Flake/Snowflake has a finite range. Once exceeded, `IllegalStateException` is raised, and because wall-clock time only moves forward the state is **non-recoverable**. Reconstruct the generator with a wider `timestampBits` or a more recent `epochStart`.

### Configuration limits
- `timestampBits > 0`
- `datacenterIdBits in 1..5`
- `workerIdBits in 1..31`
- `unused(1) + timestamp + datacenter + worker <= 63` (at least 1 bit reserved for sequence)

## Tests

JUnit 6 test files:
- `src/test/kotlin/io/github/dornol/idkit/flake/SnowflakeIdGeneratorTest.kt`
- `src/test/kotlin/io/github/dornol/idkit/flake/FlakeIdGeneratorTest.kt`
- `src/test/kotlin/io/github/dornol/idkit/uuidv7/UuidV7IdGeneratorTest.kt`
- `src/test/kotlin/io/github/dornol/idkit/ulid/UlidIdGeneratorTest.kt`
- `src/test/kotlin/io/github/dornol/idkit/nanoid/NanoIdGeneratorTest.kt`

Run:
```bash
./gradlew.bat test  # Windows
./gradlew test      # macOS / Linux

# Docker-backed JDBC/Redis integration tests
./gradlew integrationTest -Didkit.requireIntegrationTests=true
```

The regular `test` task runs fast unit and component tests. Docker-backed tests whose names end
in `IntegrationTest` run through `integrationTest`; the CI build enables them explicitly.

## Performance tips

- Reuse generator instances (one singleton per process) to amortize synchronization and atomic-op cost.
- Keep the system clock in good NTP sync.
- Snowflake has a per-ms sequence ceiling of 4096.
- UUID v7 has a per-ms counter ceiling of 4096 and borrows from the clock when exceeded; sustained overload will push the embedded timestamp ahead of the wall clock.
- ULID has a per-ms randomness budget of 2⁸⁰ (≈ 1.2 × 10²⁴), which is unreachable in practice.
- NanoID generation cost is dominated by `SecureRandom.nextInt()`; for very high-volume workloads, profile before concluding it is a bottleneck.

## Benchmarks

JMH benchmarks live in `src/jmh/kotlin/` and are wired via the `me.champeau.jmh` Gradle plugin. They are not part of the published jar.

```bash
# Run all benchmarks
./gradlew jmh

# Run a single benchmark class / method
./gradlew jmh -Pjmh.includes=GeneratorThroughputBenchmark
./gradlew jmh -Pjmh.includes=BulkBenchmark.snowflakeBatch
```

Suites:
- `GeneratorThroughputBenchmark` — single-thread `nextId()` latency for all 5 generators.
- `ContentionBenchmark` — 8-thread throughput; highlights the difference between `@Synchronized` (Flake/Snowflake/ULID), lock-free CAS (UUID v7), and per-thread `SecureRandom` (NanoID).
- `BulkBenchmark` — `nextId()` loop vs `nextIds(batch)` at batch sizes 10 / 100 / 1000 for the synchronized generators.

## Logging

This library uses the SLF4J API. Without a binding it falls back to the NOP logger. Add `slf4j-simple`, `logback-classic`, or similar if you want output.

## Publishing (maintainer notes)

Configured to publish to the Central Publishing Portal via the Vanniktech Maven Publish plugin.
The release workflow uses JDK 21 because the bundled Dokka version is not compatible with JDK 25.
Set the following keys in `~/.gradle/gradle.properties`:

```
mavenCentralUsername=YOUR_CENTRAL_TOKEN
mavenCentralPassword=YOUR_CENTRAL_SECRET
signing.keyId=...
signing.password=...
signing.secretKeyRingFile=/path/to/secring.gpg
```

Publish:
```bash
./gradlew publish
```

GitHub Actions publishes automatically on pushes of `*.*.*` tags.

## License

MIT License — see the `LICENSE` file in the repo root.

## Changelog

Detailed history is in [CHANGELOG.md](CHANGELOG.md).
