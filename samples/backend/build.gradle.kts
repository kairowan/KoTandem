import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        implementation(project(":kotandem-server"))
        implementation(project(":kotandem-cache"))
        implementation(project(":kotandem-monitoring"))
        implementation(project(":kotandem-auth"))
        implementation(project(":kotandem-data"))
        implementation(project(":user-service"))
        implementation(libs.coroutines)
    }
    sourceSets.matching { it.name == "nativeMain" }.configureEach {
        dependencies {
            implementation(project(":kotandem-data-postgres"))
            implementation(project(":kotandem-data-mysql"))
            implementation(project(":kotandem-data-sqlite"))
            implementation(project(":kotandem-cache-redis"))
            implementation(project(":kotandem-monitoring-otlp"))
        }
    }
    sourceSets.commonTest.dependencies {
        implementation(project(":user-client"))
        implementation(project(":kotandem-client"))
        implementation(libs.coroutines.test)
    }
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable { entryPoint = "io.kotandem.app.backend.bootstrap.main" }
    }
}
