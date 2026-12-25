plugins { alias(libs.plugins.multiplatform) }

kotlin {
    sourceSets.commonMain.dependencies { api(project(":kotandem-data")) }
    sourceSets.matching { it.name == "nativeTest" }.configureEach {
        dependencies { implementation(project(":kotandem-test")) }
    }
}

// 真实数据库测试只由隔离的临时实例驱动，不读取开发机的默认数据库。
if (providers.gradleProperty("koPostgresTest").orNull == "true") {
    // 与普通 Native 单元测试分离，避免复用不同源集生成的 test.kexe。
    layout.buildDirectory.set(layout.projectDirectory.dir("build/integration"))
    kotlin.sourceSets.matching { it.name == "nativeTest" }.configureEach { kotlin.srcDir("src/postgresTest/kotlin") }
}

kotlin.targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
    compilations.getByName("main").cinterops.create("readiness")
}
