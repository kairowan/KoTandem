plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}

kotlin {
    sourceSets.commonMain.dependencies {
        implementation(libs.coroutines)
        implementation(libs.json)
        implementation(libs.okio)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
