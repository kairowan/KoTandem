plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-sync"))
        api(libs.coroutines)
        api(libs.json)
        implementation(libs.okio)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
