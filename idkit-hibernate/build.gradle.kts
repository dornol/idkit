plugins {
    kotlin("jvm")
    `java-library`
    id("com.vanniktech.maven.publish") version "0.34.0"
    id("signing")
}

group = rootProject.group
version = rootProject.version

repositories { mavenCentral() }

/** Newest Hibernate line verified alongside the 6.6 compile baseline (requires Java 17). */
val hibernate7Version = "7.4.15.Final"

dependencies {
    api(project(":"))
    // The JPA provider is the application's choice; compile against the oldest supported line
    // (6.6, used by Spring Boot 3.4) and let the application bring its own Hibernate.
    compileOnly(libs.hibernateCore)
    testImplementation(libs.hibernateCore)
    testImplementation(libs.h2)
    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testRuntimeOnly(libs.junitLauncher)
}

kotlin {
    jvmToolchain(11)
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
}
java { toolchain { languageVersion.set(JavaLanguageVersion.of(11)) } }
tasks.test { useJUnitPlatform() }

// Re-run the same compiled tests against Hibernate 7 on a Java 17 runtime, so the generator is
// verified on both supported Hibernate lines without a second source set.
val hibernate7TestRuntime by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.testImplementation.get(), configurations.testRuntimeOnly.get())
    resolutionStrategy.force("org.hibernate.orm:hibernate-core:$hibernate7Version")
}

val testHibernate7 by tasks.registering(Test::class) {
    description = "Runs the Hibernate integration tests against Hibernate $hibernate7Version."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + hibernate7TestRuntime
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) })
    systemProperty("idkit.expectedHibernateMajor", "7")
    shouldRunAfter(tasks.test)
}
tasks.test { systemProperty("idkit.expectedHibernateMajor", "6") }
tasks.named("check") { dependsOn(testHibernate7) }
tasks.withType<org.gradle.testing.jacoco.tasks.JacocoReport>().configureEach {
    executionData(layout.buildDirectory.file("jacoco/testHibernate7.exec"))
}
tasks.withType<org.gradle.testing.jacoco.tasks.JacocoCoverageVerification>().configureEach {
    dependsOn(testHibernate7)
    executionData(layout.buildDirectory.file("jacoco/testHibernate7.exec"))
}

signing { sign(publishing.publications) }
mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)
    coordinates("io.github.dornol", "idkit-hibernate", "$version")
    pom {
        name = "idkit-hibernate"
        description = "Hibernate ORM identifier generator backed by idkit generators"
        url = "https://github.com/dornol/idkit/"
        inceptionYear = "2025"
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
