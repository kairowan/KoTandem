plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies { api(project(":kotandem-data")) }
}
