plugins { id("com.android.library") }

android {
    namespace = "io.kotandem.app.android"
    compileSdk = 37
    defaultConfig {
        minSdk = 23
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    api(project(":kotandem-offline-room"))
    api(project(":user-client"))
    implementation("androidx.work:work-runtime:2.11.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
