plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}

kotlin {
    sourceSets.commonMain.dependencies {
        api(libs.json)
        implementation(libs.coroutines)
        implementation(libs.okio)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
