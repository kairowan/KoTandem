plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-contract"))
        api(project(":kotandem-core"))
        api(project(":kotandem-sync"))
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
