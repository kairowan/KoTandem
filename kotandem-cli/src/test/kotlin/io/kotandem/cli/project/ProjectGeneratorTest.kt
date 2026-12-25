package io.kotandem.cli.project

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ProjectGeneratorTest
 * Description: 验证项目初始化规格解析、多端/数据库模板规划、HTTP 特性参数与诊断 JSON 结构。
 */
class ProjectGeneratorTest {
    @Test
    fun doctorChecksNativeGcTriggerRange() {
        fun checkTrigger(value: String) =
            validateConfig("kotandem:\n  runtime:\n    gcTriggerPercent: $value", "application")

        for (value in listOf("51", "60", "100")) {
            val result = checkTrigger(value)
            assertTrue(result.errors.isEmpty())
            assertTrue(result.warnings.isEmpty())
        }
        for (value in listOf("50", "101", "0.6")) {
            assertTrue(checkTrigger(value).errors.single().contains("runtime.gcTriggerPercent"))
        }
    }

    @Test
    fun kmpMobilePresetConfiguresSharedClientSqliteAndOffline() {
        val command = parseCommand(
            arrayOf("init", "mobile-app", "--package", "dev.example.mobile", "--preset", "kmp-mobile", "--dry-run", "--json")
        ) as InitCommand
        assertTrue(command.dryRun)
        assertTrue(command.json)
        val spec = resolveProjectSpec(command)
        assertEquals(ClientKind.KMP_SHARED, spec.client)
        assertEquals(DatabaseKind.SQLITE, spec.database)
        assertTrue(spec.offline)
        assertTrue(spec.modularLayout)
        assertEquals("MobileAppClient", spec.frameworkBaseName())

        val plan = planProject(spec, sdkHome = null)
        val paths = plan.files.map { it.relativePath }.toSet()
        assertTrue("kotandem.yaml" in paths)
        assertTrue("contract/build.gradle.kts" in paths)
        assertTrue("client/build.gradle.kts" in paths)
        assertTrue("server/build.gradle.kts" in paths)
        assertTrue("client/src/commonMain/kotlin/dev/example/mobile/client/sdk/GreetingClient.kt" in paths)
        assertTrue("client/src/commonTest/kotlin/dev/example/mobile/client/sdk/GreetingClientTest.kt" in paths)
        assertTrue("server/sql/001_init.sql" in paths)
        assertTrue("server/src/commonMain/kotlin/dev/example/mobile/server/persistence/GreetingRecord.kt" in paths)
        assertTrue("server/src/nativeMain/kotlin/dev/example/mobile/server/bootstrap/DatabaseBootstrap.kt" in paths)
        assertFalse("config/client.yaml" in paths)

        val clientBuild = plan.files.first { it.relativePath == "client/build.gradle.kts" }.bytes.decodeToString()
        assertTrue("XCFramework(\"MobileAppClient\")" in clientBuild)
        assertTrue("iosArm64()" in clientBuild)
        assertTrue("iosSimulatorArm64()" in clientBuild)
        assertTrue("kotandem-offline" in clientBuild)

        val appConfig = plan.files.first { it.relativePath == "config/application.yaml" }.bytes.decodeToString()
        val validation = validateConfig(appConfig, "application")
        assertTrue(validation.errors.isEmpty(), validation.errors.toString())
    }

    @Test
    fun minimalPresetKeepsClassicRootLayout() {
        val command = parseCommand(arrayOf("init", "hello-app", "--package", "dev.example.hello")) as InitCommand
        val spec = resolveProjectSpec(command)
        assertFalse(spec.modularLayout)
        assertEquals(ClientKind.NATIVE_CLI, spec.client)
        assertEquals(DatabaseKind.NONE, spec.database)
        val plan = planProject(spec, sdkHome = null)
        val paths = plan.files.map { it.relativePath }.toSet()
        assertFalse("kotandem.yaml" in paths)
        assertFalse("client/build.gradle.kts" in paths)
        assertTrue("config/client.yaml" in paths)
        assertTrue("client/src/nativeMain/kotlin/dev/example/hello/client/bootstrap/Main.kt" in paths)
    }

    @Test
    fun mavenModeUsesBomAndCustomRepository() {
        val command = parseCommand(
            arrayOf(
                "init", "cloud-app",
                "--preset", "backend",
                "--db", "postgres",
                "--sdk-mode", "maven",
                "--sdk-version", "0.2.0",
                "--maven-repo", "https://maven.example.dev/releases",
            )
        ) as InitCommand
        val spec = resolveProjectSpec(command)
        val plan = planProject(spec, sdkHome = null)
        val settings = plan.files.first { it.relativePath == "settings.gradle.kts" }.bytes.decodeToString()
        val serverBuild = plan.files.first { it.relativePath == "server/build.gradle.kts" }.bytes.decodeToString()
        assertTrue("mavenLocal()" in settings)
        assertTrue("https://maven.example.dev/releases" in settings)
        assertFalse("includeBuild(providers.environmentVariable" in settings)
        assertTrue("io.kotandem:kotandem-bom:\$sdkVersion" in serverBuild)
        assertTrue("io.kotandem:kotandem-data-postgres" in serverBuild)
        assertFalse(plan.files.any { it.relativePath == ".kotandem-home" })
    }

    @Test
    fun rejectsInvalidFlagCombinations() {
        assertFailsWith<CliUsageException> {
            resolveProjectSpec(InitCommand(target = Path.of("demo"), offline = true))
        }
        assertFailsWith<CliUsageException> {
            parseCommand(arrayOf("init", "demo", "--maven-repo", "https://example.com"))
        }
        assertFailsWith<CliUsageException> {
            parseCommand(arrayOf("init", "demo", "--db", "oracle"))
        }
        assertFailsWith<CliUsageException> {
            parseCommand(arrayOf("init", "demo", "--preset", "unknown"))
        }
    }

    @Test
    fun parsesVersionHttpFeatureAndDoctorJson() {
        assertEquals(VersionCommand, parseCommand(arrayOf("--version")))
        val feature = parseCommand(arrayOf("generate", "feature", "order", "--http")) as FeatureCommand
        assertEquals("order", feature.name)
        assertTrue(feature.http)
        val doctor = parseCommand(arrayOf("doctor", "--database", "--json")) as DoctorCommand
        assertTrue(doctor.database)
        assertTrue(doctor.json)
    }

    @Test
    fun doctorReportProducesStableJson() {
        val report = DoctorReport()
        report.add(CheckStatus.PASS, "sdk", "resolved")
        report.add(CheckStatus.SKIP, "runtime-connectivity", "offline")
        val json = report.toJson()
        assertEquals(JsonPrimitive("kotandem-doctor"), json["format"])
        assertEquals(JsonPrimitive(1), json["version"])
        assertEquals(JsonPrimitive(true), json["ok"])
        val summary = json["summary"] as JsonObject
        assertEquals(JsonPrimitive(1), summary["passed"])
        assertEquals(JsonPrimitive(1), summary["skipped"])
        val checks = json["checks"] as JsonArray
        assertEquals(2, checks.size)
    }

    @Test
    fun fullstackPresetGeneratesBackendKmpAndroidAndIosShells() {
        val command = parseCommand(
            arrayOf("init", "shop-app", "--package", "dev.example.shop", "--preset", "fullstack", "--dry-run", "--json")
        ) as InitCommand
        val spec = resolveProjectSpec(command)
        assertEquals(ClientKind.KMP_SHARED, spec.client)
        assertEquals(DatabaseKind.SQLITE, spec.database)
        assertTrue(spec.offline)
        assertTrue(spec.androidApp)
        assertTrue(spec.iosApp)
        assertEquals("ShopAppClient", spec.frameworkBaseName())

        val plan = planProject(spec, sdkHome = null)
        val paths = plan.files.map { it.relativePath }.toSet()
        assertTrue("android/build.gradle.kts" in paths)
        assertTrue("android/src/main/AndroidManifest.xml" in paths)
        assertTrue("android/src/main/kotlin/dev/example/shop/android/bootstrap/AppContainer.kt" in paths)
        assertTrue("android/src/main/kotlin/dev/example/shop/android/app/MainActivity.kt" in paths)
        assertTrue("android/src/main/kotlin/dev/example/shop/android/sync/GreetingSyncWorker.kt" in paths)
        assertTrue("ios/Sources/ShopAppApp.swift" in paths)
        assertTrue("ios/Sources/GreetingViewModel.swift" in paths)
        assertTrue("ios/Sources/ContentView.swift" in paths)
        assertTrue("ios/README.md" in paths)

        val settings = plan.files.first { it.relativePath == "settings.gradle.kts" }.bytes.decodeToString()
        val rootBuild = plan.files.first { it.relativePath == "build.gradle.kts" }.bytes.decodeToString()
        val androidBuild = plan.files.first { it.relativePath == "android/build.gradle.kts" }.bytes.decodeToString()
        val buildScript = plan.files.first { it.relativePath == "build.sh" }.bytes.decodeToString()
        val manifest = plan.files.first { it.relativePath == "kotandem.yaml" }.bytes.decodeToString()
        assertTrue("include(\"android\")" in settings)
        assertTrue("com.android.tools.build:gradle:9.2.1" in rootBuild)
        assertTrue("kotandem-offline-room" in androidBuild)
        assertTrue("androidx.work:work-runtime" in androidBuild)
        assertTrue("./gradlew --configuration-cache --console=plain -PkoTarget=jvm -PkoAndroid=true :android:assembleDebug" in buildScript)
        assertTrue("android: true" in manifest)
        assertTrue("ios: true" in manifest)
    }

    @Test
    fun rejectsMobileShellFlagsWithoutKmpShared() {
        assertFailsWith<CliUsageException> {
            resolveProjectSpec(InitCommand(target = Path.of("demo"), androidApp = true))
        }
        assertFailsWith<CliUsageException> {
            resolveProjectSpec(InitCommand(target = Path.of("demo"), iosApp = true))
        }
    }

    @Test
    fun fullFeatureOfflineAndTestGeneratorsPlanEndToEndSlice() {
        val fullCommand = parseCommand(arrayOf("generate", "feature", "product", "--full")) as FeatureCommand
        assertTrue(fullCommand.full)
        assertEquals(OfflineCommand("order"), parseCommand(arrayOf("generate", "offline", "order")))
        assertEquals(TestCommand("order"), parseCommand(arrayOf("generate", "test", "order")))

        val tempRoot = Files.createTempDirectory("kotandem-fullstack-test")
        try {
            val spec = resolveProjectSpec(
                InitCommand(
                    target = tempRoot.resolve("demo-shop"),
                    packageName = "dev.example.shop",
                    preset = ProjectPreset.FULLSTACK,
                )
            )
            val projectDir = tempRoot.resolve("demo-shop")
            val initPlan = planProject(spec, sdkHome = null)
            for (entry in initPlan.files) {
                val target = projectDir.resolve(entry.relativePath)
                Files.createDirectories(target.parent)
                Files.write(target, entry.bytes)
            }
            val manifest = readProjectManifest(projectDir)
            assertTrue(manifest.offline)
            assertTrue(manifest.androidApp)
            assertTrue(manifest.iosApp)

            val project = KoTandemProject(
                root = projectDir,
                appPackage = "dev.example.shop",
                modules = moduleDirectories(projectDir),
                contractModule = "contract",
                clientModule = "client",
                serverModule = "server",
                sdk = null,
                sdkMode = SdkMode.LOCAL,
                clientKind = ClientKind.KMP_SHARED,
                offline = true,
                androidApp = true,
                iosApp = true,
            )

            val fullPlan = planFullFeature(project, "product")
            applyPlan(projectDir, fullPlan)
            val createdPaths = fullPlan.files.map { it.relativePath }.toSet()
            assertTrue("contract/src/commonMain/kotlin/dev/example/shop/contract/api/ProductApi.kt" in createdPaths)
            assertTrue("contract/src/commonMain/kotlin/dev/example/shop/contract/dto/ProductDto.kt" in createdPaths)
            assertTrue("server/src/commonMain/kotlin/dev/example/shop/server/service/ProductService.kt" in createdPaths)
            assertTrue("server/src/commonMain/kotlin/dev/example/shop/server/persistence/ProductEntity.kt" in createdPaths)
            assertTrue("server/src/commonMain/kotlin/dev/example/shop/server/persistence/ProductRepository.kt" in createdPaths)
            assertTrue("server/sql/002_create_products.sql" in createdPaths)
            assertTrue("client/src/commonMain/kotlin/dev/example/shop/client/sdk/ProductClient.kt" in createdPaths)
            assertTrue("client/src/commonTest/kotlin/dev/example/shop/client/sdk/ProductClientTest.kt" in createdPaths)
            assertTrue("server/src/commonTest/kotlin/dev/example/shop/server/service/ProductServiceTest.kt" in createdPaths)

            val clientSource = Files.readString(
                projectDir.resolve("client/src/commonMain/kotlin/dev/example/shop/client/sdk/ProductClient.kt")
            )
            assertTrue("OfflineRepository" in clientSource)
            assertTrue("OfflineWriteQueue" in clientSource)

            val migrationSql = Files.readString(projectDir.resolve("server/sql/002_create_products.sql"))
            assertTrue("CREATE TABLE IF NOT EXISTS products" in migrationSql)

            // 单独先生成普通 feature，再分别补充 offline 与 test 切片。
            applyPlan(projectDir, planFeature(project, "order"))
            val offlinePlan = planOfflineClient(project, "order")
            applyPlan(projectDir, offlinePlan)
            assertTrue(Files.isRegularFile(projectDir.resolve("client/src/commonMain/kotlin/dev/example/shop/client/sdk/OrderClient.kt")))
            val testPlan = planFeatureTests(project, "order")
            applyPlan(projectDir, testPlan)
            assertTrue(Files.isRegularFile(projectDir.resolve("server/src/commonTest/kotlin/dev/example/shop/server/service/OrderServiceTest.kt")))
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
