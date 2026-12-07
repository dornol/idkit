plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish") version "0.37.0"
    id("signing")
}

group = rootProject.group
version = rootProject.version

repositories { mavenCentral() }

dependencies {
    api(project(":"))
    api(libs.r2dbcSpi)
    // The store blocks on its own threads (startup and the heartbeat scheduler) and composes the
    // R2DBC publishers with Reactor, which every mainstream R2DBC driver already depends on.
    implementation(libs.reactorCore)
    implementation(libs.slf4jApi)
    compileOnly(libs.micrometerCore)
    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testRuntimeOnly(libs.junitLauncher)
    testImplementation(libs.micrometerCore)
    testImplementation(libs.testcontainers)
    testImplementation(libs.r2dbcPostgresql)
    testImplementation(libs.r2dbcMysql)
    testImplementation(libs.r2dbcMariadb)
    testImplementation(libs.r2dbcMssql)
    testImplementation(libs.oracleR2dbc)
    testImplementation(libs.r2dbcPool)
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
    description = "Runs Docker-backed R2DBC integration tests."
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

signing { sign(publishing.publications) }
mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)
    coordinates("io.github.dornol", "idkit-r2dbc", "$version")
    pom {
        name = "idkit-r2dbc"
        description = "R2DBC worker identity leases for idkit"
        url = "https://github.com/dornol/idkit/"
        inceptionYear = "2026"
        licenses { license { name = "MIT"; url = "https://github.com/dornol/idkit/blob/main/LICENSE" } }
        issueManagement { system = "GitHub"; url = "https://github.com/dornol/idkit/issues" }
        developers { developer { id = "dornol"; name = "dhkim"; email = "dhkim@dornol.dev"; url = "https://github.com/dornol/" } }
        scm {
            url = "https://github.com/dornol/idkit/"
            connection = "scm:git:git://github.com/dornol/idkit.git"
            developerConnection = "scm:git:ssh://git@github.com/dornol/idkit.git"
        }
    }
}
