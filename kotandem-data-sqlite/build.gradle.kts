plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies { api(project(":kotandem-data")) }
    sourceSets.matching { it.name == "nativeTest" }.configureEach {
        dependencies { implementation(project(":kotandem-test")) }
    }
}
