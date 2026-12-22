plugins {
    alias(libs.plugins.jvm)
    `java-gradle-plugin`
}

group = "io.kotandem"
version = "0.1.0-SNAPSHOT"
dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    testImplementation(kotlin("test"))
    testImplementation(gradleTestKit())
}

gradlePlugin {
    plugins {
        create("kotandem") {
            id = "io.kotandem"
            implementationClass = "io.kotandem.gradle.plugin.generation.KoTandemPlugin"
        }
    }
}
apply(from = "../tools/standards.gradle.kts")
