plugins { alias(libs.plugins.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-rpc"))
        api(project(":kotandem-file"))
        api(libs.ktor.client.core)
        implementation(libs.coroutines)
    }
    sourceSets.commonTest.dependencies {
        implementation(libs.ktor.client.mock)
        implementation(libs.coroutines.test)
    }
    // 单目标构建只配置已启用的源集。浏览器的 Js 引擎由 ktor-client-core 提供。
    sourceSets.configureEach {
        when (name) {
            "jvmMain" -> dependencies { implementation(libs.ktor.client.okhttp) }
            "jvmTest" -> dependencies {
                implementation(libs.ktor.server)
                implementation(libs.server.websockets)
            }
            "appleMain" -> dependencies { implementation(libs.ktor.client.darwin) }
            "linuxMain" -> dependencies { implementation(libs.ktor.client.cio) }
        }
    }
}

kotlin.targets.withType<org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget>().configureEach {
    val tests = compilations.getByName("test")
    tasks.register<JavaExec>("clientBenchmark") {
        group = "verification"
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("io.kotandem.client.transport.ClientBenchmarkKt")
        maxHeapSize = "512m"
    }
}
