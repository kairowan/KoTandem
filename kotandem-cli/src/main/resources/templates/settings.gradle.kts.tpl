pluginManagement {
    val sdk = providers.environmentVariable("KOTANDEM_HOME").orNull ?: file(".kotandem-home").readText().trim()
    includeBuild("$sdk/kotandem-gradle-plugin")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement { repositories { mavenCentral() } }
includeBuild(providers.environmentVariable("KOTANDEM_HOME").orNull ?: file(".kotandem-home").readText().trim())
rootProject.name = "@name@"
include("contract", "client", "server")
