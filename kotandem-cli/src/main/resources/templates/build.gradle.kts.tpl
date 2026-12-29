import io.kotandem.gradle.plugin.generation.serverExecutable
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    alias(libs.plugins.multiplatform) apply false
    alias(libs.plugins.serialization) apply false
    id("io.kotandem")
}

extra["kotandemApplicationPackage"] = "@pkg@"
apply(from = "tools/standards.gradle.kts")

val sdkVersion = "0.1.0-SNAPSHOT"
val coroutineLibrary = libs.coroutines
val ktorServer = libs.ktor.server
dependencies { add("kotandemGenerator", "io.kotandem:kotandem-codegen:$sdkVersion") }

val selected = providers.gradleProperty("koTarget").orNull ?: when (System.getProperty("os.name")) {
    "Mac OS X" -> "macosArm64"
    "Linux" -> if (System.getProperty("os.arch") == "aarch64") "linuxArm64" else "linuxX64"
    else -> error("Use a supported Native host")
}

subprojects {
    val role = name
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    if (role == "contract") apply(plugin = "org.jetbrains.kotlin.plugin.serialization")
    extensions.configure<KotlinMultiplatformExtension> {
        val target = when (selected) {
            "macosArm64" -> macosArm64()
            "linuxX64" -> linuxX64()
            "linuxArm64" -> linuxArm64()
            else -> error("Use ./build.sh or specify -PkoTarget")
        }
        if (role == "server") project.serverExecutable(target, "@pkg@.server.bootstrap", sdkVersion, ktorServer)
        if (role == "client") target.binaries.executable { entryPoint = "@pkg@.$role.bootstrap.main" }
        sourceSets.commonMain.dependencies {
            if (role == "contract") {
                api("io.kotandem:kotandem-contract:$sdkVersion")
            } else {
                implementation(project(":contract"))
                implementation("io.kotandem:kotandem-$role:$sdkVersion")
                if (role == "client") implementation("io.kotandem:kotandem-config:$sdkVersion")
                implementation(coroutineLibrary)
            }
        }
    }
}

kotandem {
    compatibility(project(":contract"), baseline = "contract.json")
    rpc(
        api = "@pkg@.contract.api.GreetingApi",
        contract = project(":contract"),
        client = project(":client"),
        server = project(":server"),
        proxyPackage = "@pkg@.client.proxy",
        bindingPackage = "@pkg@.server.routing",
    )
    assembly(project(":server"), "@pkg@.server.bootstrap") {
        bind("greeting", "@pkg@.server.service.GreetingService", "@pkg@.server.service.GreetingService", "prefix")
        bind("prefix", "kotlin.String", "@pkg@.server.service.greetingPrefix")
    }
}
