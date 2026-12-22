plugins {
    alias(libs.plugins.jvm)
    application
}

dependencies {
    implementation(libs.json)
    testImplementation(kotlin("test"))
}

application { mainClass.set("io.kotandem.cli.project.MainKt") }
apply(from = "../tools/standards.gradle.kts")
