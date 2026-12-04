# Spring Boot consumer smoke test

This sample depends on the JDBC, Redis, and R2DBC idkit starters and selects one backend per test
through `idkit.backend`. It is also a Spring MVC application whose controller binds idkit ids from
request text (`@EncodedId`, TypeID → `TypeIdComponents`, `@ValidTypeId`, a typed `TypeIdType`).

Run it from this directory:

```bash
../../gradlew test
```

The tests start PostgreSQL and Redis with Testcontainers and verify that a Java Spring Boot
application can inject `IdGenerator<Long>` for each backend; the JDBC test also calls the
controller over HTTP. Docker is required.

Spring Boot backs `DataSourceAutoConfiguration` off whenever an R2DBC `ConnectionFactory` exists,
so `application.yml` excludes `R2dbcAutoConfiguration` by default. The r2dbc mode replaces that
exclusion with `DataSourceAutoConfiguration`: it runs as an R2DBC-only application, without JPA.

## Native image smoke check

The same sample is built as a GraalVM native image in CI (`native-smoke` job in
`.github/workflows/test.yml`). `NativeSmokeRunner` exercises the leased generator, a JPA entity
with `@IdKitGenerated` (R2DBC mode: the generator directly), `@JsonStringId` serialization, the
lease/generator metrics, and the controller's id binding over HTTP; in R2DBC mode it also checks
that Boot pooled the `ConnectionFactory` (`spring-boot-starter-data-r2dbc` brings `r2dbc-pool`) and runs a fenced R2DBC
write. It then prints `IDKIT_SMOKE_OK` and exits. Spring AOT fixes auto-configuration
conditions at build time, so one image is built per backend and always contains the runner:

```bash
# Requires a GraalVM JDK (GRAALVM_HOME or JAVA_HOME) and running PostgreSQL / Redis.
../../gradlew nativeCompile -PnativeBackend=jdbc      # or redis, r2dbc
build/native/nativeCompile/idkit-spring-boot-consumer --server.port=0 \
  --spring.datasource.url=jdbc:postgresql://localhost:5432/idkit \
  --spring.datasource.username=idkit --spring.datasource.password=idkit \
  --spring.jpa.hibernate.ddl-auto=create-drop \
  --idkit.backend=jdbc --idkit.jdbc.auto-initialize=true

# r2dbc: an R2DBC-only image; pass the exclusion it was built with. Boot registers its
# R2dbcConnectionDetails only when spring.r2dbc.url is set, and AOT freezes that condition, so the
# build passes a placeholder URL (see build.gradle.kts); the real one is given here.
build/native/nativeCompile/idkit-spring-boot-consumer --server.port=0 \
  --spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration \
  --spring.r2dbc.url=r2dbc:postgresql://localhost:5432/idkit \
  --spring.r2dbc.username=idkit --spring.r2dbc.password=idkit \
  --idkit.backend=r2dbc --idkit.r2dbc.auto-initialize=true
```
