plugins {
    alias(libs.plugins.jvm)
    application
}

apply(from = "../../../tools/standards.gradle.kts")

dependencies {
    implementation(libs.ktor.server)
    implementation(libs.json)
    implementation("com.google.code.gson:gson:2.13.1")
    implementation("org.postgresql:postgresql:42.7.8")
    runtimeOnly("com.kohlschutter.junixsocket:junixsocket-core:2.10.1")
}

application { mainClass.set("io.kotandem.benchmark.ktor.MainKt") }

val javaReference by tasks.registering(CreateStartScripts::class) {
    applicationName = "java-reference"
    mainClass.set("io.kotandem.benchmark.JavaReference")
    defaultJvmOpts = listOf("-Dsun.net.httpserver.nodelay=true")
    classpath = tasks.startScripts.get().classpath
    outputDir = layout.buildDirectory.dir("java-scripts").get().asFile
}
distributions.main {
    contents { from(javaReference) { into("bin"); filePermissions { unix("755") } } }
}
