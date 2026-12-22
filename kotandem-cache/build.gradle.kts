plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-core"))
        implementation(libs.coroutines)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
