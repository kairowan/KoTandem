plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}

kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-sync"))
        api(libs.coroutines)
        api(libs.json)
        implementation(libs.okio)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    // 真机复用相同测试代码，签名和钥匙串权限由设备测试宿主提供。
    sourceSets.matching { it.name == "iosArm64Test" }.configureEach { kotlin.srcDir("src/iosKeychainTest/kotlin") }
}

// 真实 Secret Service 仅由隔离的 D-Bus 会话驱动，普通 Linux 测试不接触桌面钥匙串。
if (providers.gradleProperty("koSecretServiceTest").orNull == "true") {
    layout.buildDirectory.set(layout.projectDirectory.dir("build/integration"))
    kotlin.sourceSets.matching { it.name == "linuxTest" }.configureEach { kotlin.srcDir("src/secretServiceTest/kotlin") }
}

// 独立启动的 Kotlin 测试没有钥匙串服务。只为指定的已启动模拟器链接测试应用标识。
providers.gradleProperty("koKeychainSimulator").orNull?.let { simulator ->
    layout.buildDirectory.set(layout.projectDirectory.dir("build/integration"))
    kotlin.sourceSets.named("iosSimulatorArm64Test") { kotlin.srcDir("src/iosKeychainTest/kotlin") }
    val entitlements = file("src/iosKeychainTest/Keychain.entitlements")
    kotlin.targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()
        .named("iosSimulatorArm64") {
            binaries.getTest("DEBUG").apply {
                linkerOpts("-sectcreate", "__TEXT", "__entitlements", entitlements.absolutePath)
                linkTaskProvider.configure { inputs.file(entitlements) }
            }
        }
    tasks.named<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>("iosSimulatorArm64Test") {
        standalone.set(false)
        device.set(simulator)
    }
}
