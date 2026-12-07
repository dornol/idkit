plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish") version "0.37.0"
    id("signing")
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
}

dependencies {
    api(project(":"))
    api(libs.lettuce)
    implementation(libs.slf4jApi)
    compileOnly(libs.micrometerCore)
    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testRuntimeOnly(libs.junitLauncher)
    testImplementation(libs.micrometerCore)
    testImplementation(libs.testcontainers)
}

kotlin {
    jvmToolchain(17)
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

tasks.test {
    useJUnitPlatform()
    exclude("**/*IntegrationTest.class")
}

val integrationTest by tasks.registering(Test::class) {
    description = "Runs Docker-backed Redis integration tests."
    group = "verification"
    useJUnitPlatform()
    include("**/*IntegrationTest.class")
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    shouldRunAfter(tasks.test)
}

/**
 * Oldest Lettuce line verified: the one Spring Boot 4.0 manages (`lettuce.version` in its BOM).
 * Pinned through `eachDependency` rather than a `group:name:version` string so Dependabot does not
 * rewrite it to the version it bumps the compile dependency to.
 */
val oldestLettuceVersion = "6.8.2.RELEASE"

// Re-run the integration tests with Lettuce forced down to the oldest supported line, so an
// application whose dependency management pins Lettuce 6.8 (Spring Boot 4.0) is verified too.
val oldestLettuceTestRuntime by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.testImplementation.get(), configurations.testRuntimeOnly.get())
    resolutionStrategy.eachDependency {
        if (requested.group == "io.lettuce" && requested.name == "lettuce-core") useVersion(oldestLettuceVersion)
    }
}

val integrationTestOldestLettuce by tasks.registering(Test::class) {
    description = "Runs the Redis integration tests against Lettuce $oldestLettuceVersion."
    group = "verification"
    useJUnitPlatform()
    include("**/*IntegrationTest.class")
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + oldestLettuceTestRuntime
    systemProperty("idkit.expectedLettuceVersion", oldestLettuceVersion)
    shouldRunAfter(integrationTest)
}

tasks.named("check") { dependsOn(integrationTest, integrationTestOldestLettuce) }

tasks.withType<org.gradle.testing.jacoco.tasks.JacocoReport>().configureEach {
    executionData(layout.buildDirectory.file("jacoco/integrationTestOldestLettuce.exec"))
    executionData(layout.buildDirectory.file("jacoco/integrationTest.exec"))
}
tasks.withType<org.gradle.testing.jacoco.tasks.JacocoCoverageVerification>().configureEach {
    dependsOn(integrationTest, integrationTestOldestLettuce)
    executionData(layout.buildDirectory.file("jacoco/integrationTest.exec"))
    executionData(layout.buildDirectory.file("jacoco/integrationTestOldestLettuce.exec"))
}

signing {
    sign(publishing.publications)
}

mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)
    coordinates("io.github.dornol", "idkit-redis", "$version")

    pom {
        name = "idkit-redis"
        description = "Redis worker identity leases for idkit"
        url = "https://github.com/dornol/idkit/"
        inceptionYear = "2025"
        licenses {
            license {
                name = "MIT"
                url = "https://github.com/dornol/idkit/blob/main/LICENSE"
            }
        }
        issueManagement {
            system = "GitHub"
            url = "https://github.com/dornol/idkit/issues"
        }
        developers {
            developer {
                id = "dornol"
                name = "dhkim"
                email = "dhkim@dornol.dev"
                url = "https://github.com/dornol/"
            }
        }
        scm {
            url = "https://github.com/dornol/idkit/"
            connection = "scm:git:git://github.com/dornol/idkit.git"
            developerConnection = "scm:git:ssh://git@github.com/dornol/idkit.git"
        }
    }
}
