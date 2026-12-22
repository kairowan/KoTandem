plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.jvmMain.dependencies {
        implementation(libs.kotlin.compiler)
        implementation(libs.json)
    }
}
