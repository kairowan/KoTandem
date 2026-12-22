plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-monitoring"))
        api(project(":kotandem-client"))
    }
    sourceSets.commonTest.dependencies {
        implementation(libs.ktor.client.mock)
        implementation(libs.coroutines.test)
    }
}
