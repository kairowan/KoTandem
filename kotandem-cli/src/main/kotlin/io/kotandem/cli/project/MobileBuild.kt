package io.kotandem.cli.project

/** 共享 UI 只包含所选移动平台，客户端 SDK 仍可独立导出。 */
internal fun renderMobileBuild(spec: ProjectSpec): String = buildString {
    appendLine(
        """
        plugins {
            alias(libs.plugins.multiplatform)
            alias(libs.plugins.compose.compiler)
            alias(libs.plugins.compose.multiplatform)
        }
        """.trimIndent()
    )
    appendLine()
    if (spec.androidApp) {
        // 在仅构建 iOS 的 Xcode 任务中保留 Kotlin DSL 类型，但不注册 Android 目标。
        appendLine("""if (findProject(":android") != null) apply(plugin = "com.android.kotlin.multiplatform.library")""")
        appendLine()
    }
    appendLine("kotlin {")
    if (spec.androidApp) {
        appendLine(
            """
            |    targets.withType<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget>().configureEach {
            |        namespace = "${spec.packageName}.mobile"
            |        compileSdk = libs.versions.android.compileSdk.get().toInt()
            |        minSdk = libs.versions.android.minSdk.get().toInt()
            |        withHostTest {}
            |    }
            """.trimMargin()
        )
    }
    if (spec.iosApp) {
        appendLine(
            """
            |    val target = providers.gradleProperty("koTarget").orNull
            |    if (System.getProperty("os.name") == "Mac OS X" && target != "jvm") {
            |        buildList {
            |            if (target == null || target == "iosArm64") add(iosArm64())
            |            if (target == null || target == "iosSimulatorArm64") add(iosSimulatorArm64())
            |        }.forEach { ios ->
            |            ios.binaries.framework {
            |                baseName = "${spec.appTypePrefix()}UI"
            |                isStatic = true
            |            }
            |        }
            |    }
            """.trimMargin()
        )
    }
    // 离线入口的公开签名包含客户端 SDK 提供的 LocalStore。
    val clientScope = if (spec.offline) "api" else "implementation"
    appendLine(
        """
        |    sourceSets.commonMain.dependencies {
        |        $clientScope(project(":client"))
        |        implementation(libs.coroutines)
        |        implementation(libs.compose.ui)
        |        implementation(libs.compose.foundation)
        |        implementation(libs.compose.material3)
        |    }
        |    sourceSets.commonTest.dependencies {
        |        implementation(kotlin("test"))
        |        implementation(libs.coroutines.test)
        |    }
        |}
        """.trimMargin()
    )
}

/** Android 应用按需接入 Room 与后台同步，两个模块从同一版本目录读取 SDK 级别。 */
internal fun renderAndroidAppBuild(spec: ProjectSpec): String = buildString {
    appendLine("plugins {")
    appendLine("""    id("com.android.application")""")
    appendLine("    alias(libs.plugins.compose.compiler)")
    if (spec.offline) appendLine("""    id("com.google.devtools.ksp")""")
    appendLine("}")
    appendLine()
    appendLine(
        """
        android {
            namespace = "${spec.packageName}.android"
            compileSdk = libs.versions.android.compileSdk.get().toInt()
            buildFeatures { compose = true }
            defaultConfig {
                applicationId = "${spec.packageName}.android"
                minSdk = libs.versions.android.minSdk.get().toInt()
                targetSdk = libs.versions.android.targetSdk.get().toInt()
                versionCode = 1
                versionName = "0.1.0"
            }
        }

        dependencies {
            implementation(project(":mobile"))
            implementation(libs.android.activity.compose)
        """.trimIndent()
    )
    if (spec.offline) {
        appendLine(
            """
            |    implementation(project(":client"))
            |    implementation(libs.coroutines)
            |    implementation(libs.android.room.runtime)
            |    ksp(libs.android.room.compiler)
            |    implementation(libs.android.work)
            """.trimMargin()
        )
    }
    appendLine("}")
    if (spec.offline) appendLine("""ksp { arg("room.schemaLocation", file("schemas").absolutePath) }""")
}
