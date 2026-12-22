plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-core"))
        api(libs.coroutines)
        implementation(libs.kaml)
        implementation(libs.okio)
        implementation(libs.json)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
