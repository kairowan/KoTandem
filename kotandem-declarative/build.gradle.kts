plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-core"))
        api(project(":kotandem-contract"))
        api(project(":kotandem-cache"))
        api(project(":kotandem-data"))
        api(project(":kotandem-scheduler"))
        api(project(":kotandem-server"))
        api(libs.json)
        implementation(libs.coroutines)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    if (targets.findByName("jvm") != null) {
        sourceSets.jvmTest.dependencies {
            implementation(project(":kotandem-codegen"))
            implementation(libs.kotlin.compiler)
        }
    }
}
