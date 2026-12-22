pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement { repositories { mavenCentral() } }

rootProject.name = "kotandem-engineering-example"
include("core", "server", "monitoring", "backend")
