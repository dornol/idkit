pluginManagement {
    plugins {
        kotlin("jvm") version "2.4.10"
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "idkit"
include(":idkit-redis")
include(":idkit-jdbc")
include(":idkit-r2dbc")
include(":idkit-jackson")
include(":idkit-hibernate")
include(":idkit-spring-boot-autoconfigure")
include(":idkit-spring-boot-starter-jdbc")
include(":idkit-spring-boot-starter-redis")
include(":idkit-spring-boot-starter-r2dbc")
include(":idkit-bom")
