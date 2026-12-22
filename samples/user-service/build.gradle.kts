plugins { alias(libs.plugins.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":user-contract"))
        implementation(project(":kotandem-declarative"))
        implementation(libs.coroutines)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
}
