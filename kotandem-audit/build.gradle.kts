plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-core"))
        implementation(libs.coroutines)
        implementation(libs.okio)
        implementation(libs.json)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
