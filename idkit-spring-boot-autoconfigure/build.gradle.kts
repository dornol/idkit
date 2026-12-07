plugins {
    kotlin("jvm")
    id("java-library")
    id("com.vanniktech.maven.publish") version "0.37.0"
    id("signing")
}

group = rootProject.group
version = rootProject.version

repositories { mavenCentral() }

dependencies {
    // Compile against the oldest supported Spring Boot 4 line; the BOM aligns Spring Framework,
    // Jackson 3, Hibernate, and Micrometer with that baseline. Applications bring their own Boot.
    val boot = platform(libs.springBootDependencies)
    api(project(":"))
    compileOnly(boot)
    compileOnly(project(":idkit-jdbc"))
    compileOnly(project(":idkit-r2dbc"))
    compileOnly("io.r2dbc:r2dbc-spi")
    compileOnly(project(":idkit-redis"))
    compileOnly(project(":idkit-jackson"))
    compileOnly(project(":idkit-hibernate"))
    compileOnly("tools.jackson.core:jackson-databind")
    compileOnly("org.springframework.boot:spring-boot-autoconfigure")
    compileOnly("org.springframework.boot:spring-boot-actuator")
    compileOnly("org.springframework.boot:spring-boot-health")
    compileOnly("org.springframework.boot:spring-boot-hibernate")
    compileOnly("io.micrometer:micrometer-core")
    compileOnly("org.springframework:spring-webmvc")
    compileOnly("org.springframework:spring-webflux")
    annotationProcessor(boot)
    annotationProcessor("org.springframework.boot:spring-boot-autoconfigure-processor")

    testImplementation(boot)
    testImplementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-actuator")
    testImplementation("org.springframework.boot:spring-boot-health")
    testImplementation("org.springframework.boot:spring-boot-jackson")
    testImplementation("org.springframework.boot:spring-boot-hibernate")
    testImplementation("org.springframework.boot:spring-boot-jdbc")
    testImplementation("org.springframework.boot:spring-boot-test")
    testImplementation(project(":idkit-jdbc"))
    testImplementation(project(":idkit-r2dbc"))
    testImplementation("io.r2dbc:r2dbc-h2")
    testImplementation("org.postgresql:r2dbc-postgresql")
    testImplementation("io.r2dbc:r2dbc-pool")
    testImplementation("org.springframework:spring-r2dbc")
    // Lets tests assert on log output (logback-test.xml keeps the console at WARN).
    testImplementation("ch.qos.logback:logback-classic")
    testImplementation(project(":idkit-redis"))
    testImplementation(project(":idkit-jackson"))
    testImplementation(project(":idkit-hibernate"))
    testImplementation("com.h2database:h2")
    testImplementation("com.zaxxer:HikariCP")
    testImplementation(libs.testcontainers)
    testImplementation("org.postgresql:postgresql")
    testImplementation(libs.lettuce)
    testImplementation("io.micrometer:micrometer-core")
    testImplementation("org.springframework.boot:spring-boot-micrometer-metrics")
    testImplementation("org.springframework.boot:spring-boot-webmvc")
    testImplementation("org.springframework.boot:spring-boot-webflux")
    testImplementation("org.springframework:spring-test")
    testImplementation("jakarta.servlet:jakarta.servlet-api")
    testImplementation("jakarta.validation:jakarta.validation-api")
    testImplementation("org.hibernate.validator:hibernate-validator")
    testImplementation(libs.expressly)
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.assertj:assertj-core")
}

kotlin {
    jvmToolchain(17)
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}
java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }
tasks.test {
    useJUnitPlatform()
    exclude("**/*IntegrationTest.class")
}

val integrationTest by tasks.registering(Test::class) {
    description = "Runs Docker-backed Spring Boot integration tests."
    group = "verification"
    useJUnitPlatform()
    include("**/*IntegrationTest.class")
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    shouldRunAfter(tasks.test)
}

tasks.named("check") { dependsOn(integrationTest) }

tasks.withType<org.gradle.testing.jacoco.tasks.JacocoReport>().configureEach {
    executionData(layout.buildDirectory.file("jacoco/integrationTest.exec"))
}
tasks.withType<org.gradle.testing.jacoco.tasks.JacocoCoverageVerification>().configureEach {
    dependsOn(integrationTest)
    executionData(layout.buildDirectory.file("jacoco/integrationTest.exec"))
}

mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)
    coordinates("io.github.dornol", "idkit-spring-boot-autoconfigure", "$version")
    pom {
        name = "idkit-spring-boot-autoconfigure"
        description = "Spring Boot auto-configuration for idkit worker identity leases"
        url = "https://github.com/dornol/idkit/"
        licenses { license { name = "MIT"; url = "https://github.com/dornol/idkit/blob/main/LICENSE" } }
        developers { developer { id = "dornol"; name = "dhkim"; email = "dhkim@dornol.dev" } }
        scm {
            url = "https://github.com/dornol/idkit/"
            connection = "scm:git:git://github.com/dornol/idkit.git"
            developerConnection = "scm:git:ssh://git@github.com/dornol/idkit.git"
        }
    }
}
