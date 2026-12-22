import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        implementation(project(":kotandem-client"))
        api(project(":user-contract"))
        api(project(":kotandem-rpc"))
        implementation(libs.coroutines)
    }
    targets.withType<KotlinNativeTarget>().configureEach {
        if (name in setOf("linuxX64", "linuxArm64", "macosArm64")) {
            compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/cliMain/kotlin")
            compilations.getByName("main").defaultSourceSet.dependencies {
                implementation(project(":kotandem-config"))
                implementation(libs.kotlinx.io)
            }
            binaries.executable { entryPoint = "io.kotandem.app.client.bootstrap.main" }
        }
    }
}
