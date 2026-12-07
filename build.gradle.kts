import java.util.jar.JarFile

plugins {
    kotlin("jvm") version "2.4.10"
    id("java")
    id("com.vanniktech.maven.publish") version "0.37.0"
    id("signing")
    jacoco
    id("org.jetbrains.dokka") version "2.3.0"
    id("me.champeau.jmh") version "0.7.4"
}

group = "io.github.dornol"
version = "4.0.0"

repositories {
    mavenCentral()
}

val jakartaValidationApi = "jakarta.validation:jakarta.validation-api:3.1.1"

dependencies {
    implementation(libs.slf4jApi)
    // Jakarta Bean Validation is an optional integration point. Users who pull in idkit
    // alongside a validation engine (Spring/Quarkus/Hibernate Validator) get the annotations
    // on the classpath; users who don't incur no extra transitive dependency.
    compileOnly(jakartaValidationApi)
    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testRuntimeOnly(libs.junitLauncher)
    // compileOnly above is not on the test runtime classpath, so re-declare for tests.
    testImplementation(jakartaValidationApi)
    testImplementation(libs.hibernateValidator)
    testImplementation(libs.expressly)
}

tasks.test {
    useJUnitPlatform()
}

// Keep a per-module XML/HTML coverage report available on every verification run, with integration
// tests included. The floors (line 85%, branch 70%) sit a little below the lowest module so a real
// drop fails `check` while unrelated changes do not; raise them as coverage grows. JaCoCo counts a
// line whose call throws as missed, so error paths read lower than they are tested.
tasks.named("check") {
    dependsOn("jacocoTestReport")
    dependsOn("jacocoTestCoverageVerification")
}

tasks.withType<org.gradle.testing.jacoco.tasks.JacocoCoverageVerification>().configureEach {
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.85".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.70".toBigDecimal()
            }
        }
    }
}

subprojects {
    apply(plugin = "jacoco")
    tasks.withType<org.gradle.testing.jacoco.tasks.JacocoReport>().configureEach {
        dependsOn(tasks.withType<Test>())
        reports {
            xml.required.set(true)
            html.required.set(true)
            csv.required.set(false)
        }
    }
    // idkit-bom (java-platform) has no code and no jacoco tasks.
    pluginManager.withPlugin("java") {
        tasks.named("check") {
            dependsOn("jacocoTestReport")
            dependsOn("jacocoTestCoverageVerification")
        }
    }
    tasks.withType<org.gradle.testing.jacoco.tasks.JacocoCoverageVerification>().configureEach {
        violationRules {
            rule {
                limit {
                    counter = "LINE"
                    value = "COVEREDRATIO"
                    minimum = "0.85".toBigDecimal()
                }
                limit {
                    counter = "BRANCH"
                    value = "COVEREDRATIO"
                    minimum = "0.70".toBigDecimal()
                }
            }
        }
    }
}

// Library modules published to Maven Central, each with the stable JPMS name its jar declares
// through `Automatic-Module-Name` (without it the module name is derived from the jar file name).
// `idkit-bom` reads this map for its constraints, so a new library module is added here only.
val idkitLibraryModules: Map<String, String> = linkedMapOf(
    ":" to "io.github.dornol.idkit",
    ":idkit-jdbc" to "io.github.dornol.idkit.jdbc",
    ":idkit-r2dbc" to "io.github.dornol.idkit.r2dbc",
    ":idkit-redis" to "io.github.dornol.idkit.redis",
    ":idkit-jackson" to "io.github.dornol.idkit.jackson",
    ":idkit-hibernate" to "io.github.dornol.idkit.hibernate",
    ":idkit-spring-boot-autoconfigure" to "io.github.dornol.idkit.spring.boot.autoconfigure",
    ":idkit-spring-boot-starter-jdbc" to "io.github.dornol.idkit.spring.boot.starter.jdbc",
    ":idkit-spring-boot-starter-redis" to "io.github.dornol.idkit.spring.boot.starter.redis",
    ":idkit-spring-boot-starter-r2dbc" to "io.github.dornol.idkit.spring.boot.starter.r2dbc",
)
extra["idkitLibraryModules"] = idkitLibraryModules.keys.toList()

/**
 * CI passes `-Didkit.requireIntegrationTests=true` so a missing Docker daemon fails the
 * Docker-backed tests instead of skipping them. The flag reaches the Gradle JVM only; forward it
 * to the test JVMs, where the tests read it.
 */
val requireIntegrationTests = providers.systemProperty("idkit.requireIntegrationTests").orElse("false")

allprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("idkit.requireIntegrationTests", requireIntegrationTests.get())
    }
    val moduleName = idkitLibraryModules[path]
    if (moduleName != null) {
        tasks.withType<Jar>().matching { it.name == "jar" }.configureEach {
            manifest { attributes("Automatic-Module-Name" to moduleName) }
        }
    }
}

// Checks every library jar against the JPMS rules for automatic modules: the manifest declares the
// expected, legal module name, and no package appears in two jars (a split package makes the jars
// unusable together on the module path).
val verifyModuleNames by tasks.registering {
    description = "Verifies the Automatic-Module-Name of every published jar and that no package is split."
    group = "verification"
    val jars = idkitLibraryModules.map { (path, moduleName) ->
        moduleName to project(path).tasks.named<Jar>("jar").flatMap { it.archiveFile }
    }
    jars.forEach { (_, jar) -> inputs.file(jar) }
    doLast {
        val javaIdentifier = Regex("[A-Za-z_$][A-Za-z0-9_$]*")
        val packageOwners = mutableMapOf<String, String>()
        jars.forEach { (moduleName, jarFile) ->
            val file = jarFile.get().asFile
            check(moduleName.split('.').all { javaIdentifier.matches(it) }) { "'$moduleName' is not a legal module name" }
            JarFile(file).use { jar ->
                val declared = jar.manifest?.mainAttributes?.getValue("Automatic-Module-Name")
                check(declared == moduleName) {
                    "${file.name} declares Automatic-Module-Name '$declared', expected '$moduleName'"
                }
                check(jar.getEntry("module-info.class") == null) { "${file.name} must stay an automatic module" }
                jar.entries().asSequence()
                    .map { it.name }
                    .filter { it.endsWith(".class") && !it.startsWith("META-INF/") && '/' in it }
                    .map { it.substringBeforeLast('/').replace('/', '.') }
                    .toSet()
                    .forEach { pkg ->
                        val owner = packageOwners.putIfAbsent(pkg, moduleName)
                        check(owner == null) { "Package $pkg is split between $owner and $moduleName" }
                    }
            }
        }
        logger.lifecycle("Verified module names: ${jars.joinToString { it.first }}")
    }
}

// The BOM must manage exactly the library modules, at the project version.
val verifyBom by tasks.registering {
    description = "Verifies that idkit-bom manages every published library module at the project version."
    group = "verification"
    val pom = project(":idkit-bom").tasks.named<GenerateMavenPom>("generatePomFileForMavenPublication")
        .map { it.destination }
    inputs.file(pom)
    val expectedArtifacts = idkitLibraryModules.keys.map { path ->
        if (path == ":") rootProject.name else path.removePrefix(":")
    }
    val expectedVersion = version.toString()
    doLast {
        val xml = pom.get().readText()
        val managed = Regex("<dependencyManagement>(.*?)</dependencyManagement>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1) ?: error("idkit-bom POM has no <dependencyManagement>")
        fun String.tag(name: String) = Regex("<$name>(.*?)</$name>").find(this)?.groupValues?.get(1)
        val actual = Regex("<dependency>(.*?)</dependency>", RegexOption.DOT_MATCHES_ALL).findAll(managed)
            .map { it.groupValues[1] }
            .map { dep ->
                check(dep.tag("groupId") == "io.github.dornol") { "Unexpected group in idkit-bom: ${dep.tag("groupId")}" }
                check(dep.tag("version") == expectedVersion) {
                    "idkit-bom manages ${dep.tag("artifactId")} at ${dep.tag("version")}, expected $expectedVersion"
                }
                dep.tag("artifactId")!!
            }
            .toList()
        check(actual.sorted() == expectedArtifacts.sorted()) { "idkit-bom manages $actual, expected $expectedArtifacts" }
        logger.lifecycle("Verified idkit-bom constraints: ${actual.joinToString()}")
    }
}

// Keep the optional Redis integration module covered by the root verification lifecycle.
tasks.named("check") {
    dependsOn(":idkit-redis:check")
    dependsOn(":idkit-jdbc:check")
    dependsOn(":idkit-jackson:check")
    dependsOn(":idkit-hibernate:check")
    dependsOn(":idkit-spring-boot-autoconfigure:check")
    dependsOn(":idkit-spring-boot-starter-jdbc:check")
    dependsOn(":idkit-spring-boot-starter-redis:check")
    dependsOn(verifyModuleNames, verifyBom)
}

// Release workflow guard: fail before signing/uploading if a module silently drops out of the
// Maven Central publication graph.
tasks.register("verifyPublicationModules") {
    doLast {
        val expected = idkitLibraryModules.keys + ":idkit-bom"
        val missingTasks = expected.filter { path ->
            project(path).tasks.findByName("publishMavenPublicationToMavenCentralRepository") == null
        }
        check(missingTasks.isEmpty()) {
            "Expected Maven Central publication task is missing for: ${missingTasks.joinToString() }"
        }
        check(expected.map { project(it).version }.distinct().size == 1) {
            "All published modules must use the same project version"
        }
        logger.lifecycle("Verified Maven Central publications: ${expected.joinToString()}")
    }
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

// JMH benchmarks live in src/jmh/kotlin. Run with `./gradlew jmh`.
// The jmh source set has no effect on the published jar — benchmark classes are excluded.
//
// CLI overrides (project properties — me.champeau.jmh does not bind these automatically):
//   -Pjmh.includes=<regex>   filter benchmarks by regex (e.g. GeneratorThroughputBenchmark)
//   -Pjmh.warmup=<n>         warmup iterations
//   -Pjmh.iterations=<n>     measurement iterations
//   -Pjmh.fork=<n>           fork count (use 0 for quick smoke runs — not statistically valid)
fun intProp(name: String, default: Int): Int =
    (project.findProperty(name) as String?)?.toInt() ?: default

jmh {
    warmupIterations.set(intProp("jmh.warmup", 3))
    iterations.set(intProp("jmh.iterations", 5))
    fork.set(intProp("jmh.fork", 1))
    timeUnit.set("us")
    resultFormat.set("TEXT")
    (project.findProperty("jmh.includes") as String?)?.let { includes.set(listOf(it)) }
}

// Generate Javadoc-like HTML for Kotlin using Dokka and package it as javadocJar (required by Maven Central)
val dokkaJavadoc by tasks.getting(org.jetbrains.dokka.gradle.DokkaTask::class)
val javadocJar by tasks.registering(Jar::class) {
    dependsOn(dokkaJavadoc)
    from(dokkaJavadoc.outputDirectory)
    archiveClassifier.set("javadoc")
}

signing {
    sign(publishing.publications)
}

mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)

    coordinates("io.github.dornol", "idkit", "$version") // 네임 스페이스, 라이브러리 이름, 버전 순서로 작성

    pom {
        name = "idkit"
        description = "Id Generator Kit"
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
