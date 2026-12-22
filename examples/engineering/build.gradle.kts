import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    kotlin("multiplatform") version "2.4.10" apply false
}

// IDE 同步保留完整矩阵。脚本只配置所选目标，避免单编译拉取其他平台的工具链。
val selectedTarget = providers.gradleProperty("exampleTarget").orNull
require(selectedTarget == null || selectedTarget in setOf("jvm", "macosArm64", "linuxX64", "linuxArm64")) {
    "Unknown exampleTarget"
}

// ponytail: 四个示例模块共用目标矩阵，新增异构目标时再提取约定插件。
subprojects {
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    extensions.configure<KotlinMultiplatformExtension> {
        if (selectedTarget == null || selectedTarget == "jvm") jvm()
        if (selectedTarget == null || selectedTarget == "macosArm64") macosArm64()
        if (selectedTarget == null || selectedTarget == "linuxX64") linuxX64()
        if (selectedTarget == null || selectedTarget == "linuxArm64") linuxArm64()
        sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
    }
}

apply(from = "../../tools/standards.gradle.kts")
