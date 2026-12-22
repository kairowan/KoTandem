plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-server"))
        api(project(":kotandem-client"))
        api(project(":kotandem-data"))
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
