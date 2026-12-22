plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}
kotlin {
    sourceSets.commonMain.dependencies { api(libs.json) }
}
