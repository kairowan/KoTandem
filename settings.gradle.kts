pluginManagement {
    includeBuild("kotandem-gradle-plugin")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement { repositories { mavenCentral() } }

rootProject.name = "KoTandem"
val clientOnly = providers.gradleProperty("koTarget").orNull in setOf("iosArm64", "iosSimulatorArm64", "js")
include("kotandem-codegen",
    "kotandem-core",
    "kotandem-scheduler",
    "kotandem-sync",
    "kotandem-contract",
    "kotandem-rpc",
    "kotandem-client",
    "kotandem-file",
    "kotandem-offline",
    "kotandem-bom")
if (!clientOnly) {
    include("kotandem-config",
        "kotandem-monitoring",
        "kotandem-monitoring-otlp",
        "kotandem-audit",
        "kotandem-cache",
        "kotandem-auth",
        "kotandem-server",
        "kotandem-test",
        "kotandem-data",
        "kotandem-declarative")
    if (providers.gradleProperty("koTarget").orNull != "jvm")
        include("kotandem-data-postgres", "kotandem-data-sqlite", "kotandem-data-mysql", "kotandem-cache-redis")
}
val samples = if (clientOnly)
                listOf("user-contract", "user-client")
             else
                 listOf("user-contract", "user-client", "user-service", "backend")
for (name in samples) {
    include(name)
    project(":$name").projectDir = file("samples/$name")
}
