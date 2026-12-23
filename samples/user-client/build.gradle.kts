import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-client"))
        api(project(":kotandem-offline"))
        api(project(":user-contract"))
        api(project(":kotandem-rpc"))
        implementation(libs.coroutines)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    targets.withType<KotlinNativeTarget>().configureEach {
        if (name in setOf("linuxX64", "linuxArm64", "macosArm64")) {
            compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/cliMain/kotlin")
            compilations.getByName("main").defaultSourceSet.dependencies {
                implementation(project(":kotandem-config"))
                implementation(project(":kotandem-data-sqlite"))
                implementation(libs.kotlinx.io)
            }
            binaries.executable { entryPoint = "io.kotandem.app.client.bootstrap.main" }
        }
    }
}
