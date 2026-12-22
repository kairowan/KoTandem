plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies { implementation(libs.coroutines) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
