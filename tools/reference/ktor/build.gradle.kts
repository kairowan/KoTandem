plugins {
    alias(libs.plugins.jvm)
    application
}

apply(from = "../../../tools/standards.gradle.kts")

dependencies {
    implementation(libs.ktor.server)
    implementation(libs.json)
    implementation("org.postgresql:postgresql:42.7.8")
    runtimeOnly("com.kohlschutter.junixsocket:junixsocket-core:2.10.1")
}

application { mainClass.set("io.kotandem.benchmark.ktor.MainKt") }
