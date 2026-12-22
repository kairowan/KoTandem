plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-cache"))
        implementation(project(":kotandem-core"))
        implementation(libs.ktor.network)
        implementation(libs.coroutines)
    }
}

if (providers.gradleProperty("koRedisTest").orNull == "true") {
    // 与普通 Native 单元测试分离，避免复用不同源集生成的 test.kexe。
    layout.buildDirectory.set(layout.projectDirectory.dir("build/integration"))
    kotlin.sourceSets.matching { it.name == "nativeTest" }.configureEach { kotlin.srcDir("src/redisTest/kotlin") }
}
