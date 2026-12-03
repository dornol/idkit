plugins {
    `java-platform`
    id("com.vanniktech.maven.publish") version "0.34.0"
    id("signing")
}

group = rootProject.group
version = rootProject.version

// One version for every idkit artifact: import this platform and declare the modules without
// versions. The managed list comes from the root build (`idkitLibraryModules`).
@Suppress("UNCHECKED_CAST")
val idkitLibraryModules = rootProject.extra["idkitLibraryModules"] as List<String>

dependencies {
    constraints {
        idkitLibraryModules.forEach { api(project(it)) }
    }
}

mavenPublishing {
    signAllPublications()
    publishToMavenCentral(automaticRelease = true)
    coordinates("io.github.dornol", "idkit-bom", "$version")
    pom {
        name = "idkit-bom"
        description = "Bill of materials aligning the versions of all idkit modules"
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
