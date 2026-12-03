plugins {
    kotlin("jvm")
    id("java-library")
    id("com.vanniktech.maven.publish") version "0.34.0"
    id("signing")
}

group = rootProject.group
version = rootProject.version

repositories { mavenCentral() }

dependencies {
    api(project(":idkit-spring-boot-autoconfigure"))
    api(project(":idkit-r2dbc"))
    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testRuntimeOnly(libs.junitLauncher)
}

kotlin { jvmToolchain(17) }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }
tasks.test { useJUnitPlatform() }

mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)
    coordinates("io.github.dornol", "idkit-spring-boot-starter-r2dbc", "$version")
    pom {
        name = "idkit-spring-boot-starter-r2dbc"
        description = "Spring Boot starter for idkit R2DBC worker identity leases"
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
