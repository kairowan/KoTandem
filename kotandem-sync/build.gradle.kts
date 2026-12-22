plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-contract"))
        api(libs.coroutines)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
