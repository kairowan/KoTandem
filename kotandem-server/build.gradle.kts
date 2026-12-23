plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-rpc"))
        api(project(":kotandem-config"))
        api(project(":kotandem-file"))
        implementation(libs.ktor.server)
        implementation(libs.server.websockets)
        implementation(libs.coroutines)
        implementation(libs.okio)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "jvmTest" }.configureEach {
        dependencies { implementation(project(":kotandem-client")) }
    }
}

kotlin.targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
    if (konanTarget.family == org.jetbrains.kotlin.konan.target.Family.LINUX) {
        compilations.getByName("main").cinterops.create("shutdown")
    }
}
