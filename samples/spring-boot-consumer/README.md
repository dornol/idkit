# Spring Boot consumer smoke test

This sample depends on both idkit Spring Boot starters and selects one backend per test through
`idkit.backend`.

Run it from this directory:

```bash
../../gradlew test
```

The tests start PostgreSQL and Redis with Testcontainers and verify that a Java Spring Boot
application can inject `IdGenerator<Long>` for either backend. Docker is required.

## Native image smoke check

The same sample is built as a GraalVM native image in CI (`native-smoke` job in
`.github/workflows/test.yml`). `NativeSmokeRunner` exercises the leased generator, a JPA entity
with `@IdKitGenerated`, `@JsonStringId` serialization, and the lease/generator metrics, then prints
`IDKIT_SMOKE_OK`. Spring AOT fixes auto-configuration conditions at build time, so one image is
built per backend and always contains the runner:

```bash
# Requires a GraalVM JDK (GRAALVM_HOME or JAVA_HOME) and running PostgreSQL / Redis.
../../gradlew nativeCompile -PnativeBackend=jdbc      # or redis
build/native/nativeCompile/idkit-spring-boot-consumer \
  --spring.datasource.url=jdbc:postgresql://localhost:5432/idkit \
  --spring.datasource.username=idkit --spring.datasource.password=idkit \
  --spring.jpa.hibernate.ddl-auto=create-drop \
  --idkit.backend=jdbc --idkit.jdbc.auto-initialize=true
```
