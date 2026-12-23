package io.kotandem.cli.project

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
}
