plugins { kotlin("multiplatform") }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":core"))
        api(project(":server"))
    }
}
