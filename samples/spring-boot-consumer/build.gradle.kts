plugins {
    java
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.graalvm.buildtools.native") version "1.1.18"
}

group = "io.github.dornol.samples"
version = "0.0.1-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-jackson")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    // The usual R2DBC setup; it brings r2dbc-pool, so Boot pools its ConnectionFactory.
    implementation("org.springframework.boot:spring-boot-starter-data-r2dbc")
    // The idkit BOM aligns every idkit module; the composite build substitutes the local projects.
    implementation(platform("io.github.dornol:idkit-bom:3.2.2"))
    implementation("io.github.dornol:idkit-spring-boot-starter-jdbc")
    implementation("io.github.dornol:idkit-spring-boot-starter-redis")
    implementation("io.github.dornol:idkit-spring-boot-starter-r2dbc")
    implementation("io.github.dornol:idkit-hibernate")
    implementation("io.github.dornol:idkit-jackson")

    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("org.postgresql:r2dbc-postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// Spring AOT evaluates auto-configuration conditions at build time, so the native image is built
// for one lease backend (`-PnativeBackend=jdbc|redis|r2dbc`, default jdbc) with the smoke runner enabled.
// The image therefore always contains the smoke runner; pass the same `--idkit.backend` at run time.
val nativeBackend = (findProperty("nativeBackend") as String?) ?: "jdbc"
tasks.named<org.springframework.boot.gradle.tasks.aot.ProcessAot>("processAot") {
    args("--idkit.backend=$nativeBackend", "--sample.smoke=true")
    // The r2dbc image is an R2DBC-only application (see application.yml); pass the same exclusion at run time.
    // Boot registers its R2dbcConnectionDetails only when spring.r2dbc.url is set, and AOT freezes that
    // condition, so give it a placeholder here; the real URL is passed at run time.
    if (nativeBackend == "r2dbc") {
        args(
            "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "--spring.r2dbc.url=r2dbc:postgresql://aot-placeholder/idkit",
        )
    }
}

// The smoke tests start Testcontainers in @DynamicPropertySource, which test AOT cannot evaluate at
// build time; the native check is the smoke image above, so keep the JVM tests out of AOT.
tasks.named("processTestAot") { enabled = false }

// Netty 4.2 frees direct buffers through shared FFM arenas on Java 25+. Without this flag some
// GraalVM releases kill the Lettuce event loop with UnsupportedFeatureError on shutdown, and the
// process never exits (seen in CI with GraalVM for JDK 25.0.2).
graalvmNative {
    binaries.named("main") {
        buildArgs.addAll("-H:+UnlockExperimentalVMOptions", "-H:+SharedArenaSupport", "-H:-UnlockExperimentalVMOptions")
    }
}
