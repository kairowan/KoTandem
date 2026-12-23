package io.kotandem.config.source

import io.kotandem.config.cache.redisFields
import io.kotandem.config.database.postgresFields
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: ReloadableConfigurationTest
 * Description: 验证配置快照初始加载、版本递增、失败保留、Flow 通知、并发重载与脱敏结果。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReloadableConfigurationTest {
    private val fields = serverFields + postgresFields + redisFields

    private fun reloadable(
        files: Map<String, String>,
        environment: Map<String, String> = emptyMap(),
        validate: (Configuration) -> Unit = { ServerSettings(it) },
    ): ReloadableConfiguration = ReloadableConfiguration.load(
        fields = fields,
        environment = environment::get,
        path = "app.yaml",
        defaultPath = "config/application.yaml",
        read = files::get,
        validate = validate,
    )

    private fun validYaml(port: Int): String = "kotandem: {server: {port: $port}}"

    private suspend fun TestScope.expectRejectedReload(
        expectedKey: String,
        initialFiles: Map<String, String> = mapOf("app.yaml" to validYaml(8101)),
        mutate: (MutableMap<String, String>, MutableMap<String, String>) -> Unit,
    ) {
        val files = initialFiles.toMutableMap()
        val env = mutableMapOf<String, String>()
        val reloadable = reloadable(files, env)
        val before = reloadable.snapshot
        val notifications = mutableListOf<ConfigurationSnapshot>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            reloadable.changes.collect { notifications += it }
        }
        mutate(files, env)
        val rejected = reloadable.tryReload()
        assertTrue(rejected is ConfigurationReloadResult.Failed, rejected.toString())
        assertEquals(expectedKey, rejected.key)
        assertEquals(1, rejected.revision)
        assertSame(before, reloadable.snapshot)
        assertEquals(1, reloadable.snapshot.revision)
        assertTrue(notifications.isEmpty())

        val error = assertFailsWith<InvalidSetting> { reloadable.reload() }
        assertEquals(expectedKey, error.key)
        assertSame(before, reloadable.snapshot)
        assertTrue(notifications.isEmpty())
        collector.cancelAndJoin()
    }

    @Test
    fun initialLoadBuildsRevisionOneSnapshotWithResolvedFields() = runTest {
        val files = mutableMapOf(
            "app.yaml" to """
                kotandem:
                  server:
                    host: localhost
                    port: 8123
                  auth:
                    token: ${'$'}{DEMO_TOKEN}
            """.trimIndent(),
        )
        val env = mutableMapOf("DEMO_TOKEN" to "token-value")
        var validations = 0
        val reloadable = reloadable(files, env) { source ->
            validations++
            ServerSettings(source)
        }
        val snapshot = reloadable.snapshot
        assertEquals(1, snapshot.revision)
        assertEquals("development", snapshot.environment)
        assertEquals("8123", snapshot.values["PORT"])
        assertEquals("token-value", snapshot.values["TOKEN"])
        assertEquals("8123", snapshot.configuration["PORT"])
        assertEquals(1, validations)
        assertEquals(ConfigurationReloadResult.Unchanged(1), reloadable.tryReload())
        assertEquals(1, reloadable.snapshot.revision)
        assertEquals(2, validations)
    }

    @Test
    fun reloadBumpsRevisionOnlyOnEffectiveChangeAndNotifiesSubscribers() = runTest {
        val files = mutableMapOf("app.yaml" to validYaml(8101))
        val env = mutableMapOf<String, String>()
        val reloadable = reloadable(files, env)
        val initial = reloadable.snapshot
        val seen = mutableListOf<ConfigurationSnapshot>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            reloadable.changes.collect { seen += it }
        }
        assertEquals(ConfigurationReloadResult.Unchanged(1), reloadable.tryReload())
        assertTrue(seen.isEmpty())

        files["app.yaml"] = "# comment only\n" + validYaml(8101)
        assertEquals(ConfigurationReloadResult.Unchanged(1), reloadable.tryReload())
        assertTrue(seen.isEmpty())

        files["app.yaml"] = validYaml(8102)
        val updated = reloadable.tryReload()
        val second = (updated as ConfigurationReloadResult.Updated).snapshot
        assertEquals(2, second.revision)
        assertEquals("8102", second.values["PORT"])
        assertEquals(1, seen.size)
        assertSame(second, seen.single())
        assertEquals(1, initial.revision)
        assertEquals("8101", initial.values["PORT"])

        assertEquals(ConfigurationReloadResult.Unchanged(2), reloadable.tryReload())
        assertSame(second, reloadable.snapshot)
        assertEquals(1, seen.size)

        env["KOTANDEM_PORT"] = "8103"
        val override = (reloadable.tryReload() as ConfigurationReloadResult.Updated).snapshot
        assertEquals(3, override.revision)
        assertEquals("8103", override.values["PORT"])
        assertEquals(2, seen.size)
        assertSame(override, seen.last())

        files["app.yaml"] = validYaml(8110)
        assertEquals(ConfigurationReloadResult.Unchanged(3), reloadable.tryReload())
        assertEquals(2, seen.size)
        env.remove("KOTANDEM_PORT")
        val fallback = (reloadable.tryReload() as ConfigurationReloadResult.Updated).snapshot
        assertEquals(4, fallback.revision)
        assertEquals("8110", fallback.values["PORT"])
        assertEquals(3, seen.size)

        collector.cancelAndJoin()
        files["app.yaml"] = validYaml(8111)
        assertTrue(reloadable.tryReload() is ConfigurationReloadResult.Updated)
        assertEquals(5, reloadable.snapshot.revision)
        assertEquals(3, seen.size)

        val later = mutableListOf<ConfigurationSnapshot>()
        val laterCollector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            reloadable.changes.collect { later += it }
        }
        assertTrue(later.isEmpty())
        files["app.yaml"] = validYaml(8112)
        assertTrue(reloadable.tryReload() is ConfigurationReloadResult.Updated)
        assertEquals(listOf(6L), later.map { it.revision })
        laterCollector.cancelAndJoin()
    }

    @Test
    fun invalidReloadsRetainOldSnapshotAndEmitNothing() = runTest {
        expectRejectedReload("CONFIG_FILE") { files, _ -> files.remove("app.yaml") }
        expectRejectedReload("CONFIG_KEY") { files, _ ->
            files["app.yaml"] = "kotandem: {server: {port: 8101, unknownField: 1}}"
        }
        expectRejectedReload("PORT") { files, _ ->
            files["app.yaml"] = "kotandem: {server: {port: not-a-number}}"
        }
        expectRejectedReload("ENV") { _, env -> env["KOTANDEM_ENV"] = "staging" }
        expectRejectedReload("ENV") { files, _ ->
            files["app-local.yaml"] = "kotandem: {application: {environment: production}}"
        }
        expectRejectedReload("TOKEN") { files, _ ->
            files["app.yaml"] = "kotandem:\n  auth:\n    token: ${'$'}{MISSING_SECRET}"
        }
        expectRejectedReload("CONFIG_SIZE") { files, _ ->
            files["app.yaml"] = "kotandem: " + "x".repeat(262_145)
        }
    }

    @Test
    fun failedApplyKeepsOldSnapshotAndCanBeRetried() = runTest {
        val files = mutableMapOf("app.yaml" to validYaml(8101))
        val reloadable = reloadable(files)
        val before = reloadable.snapshot
        files["app.yaml"] = validYaml(8102)

        val failure = reloadable.tryReload { error("resource rebuild failed") }
        assertEquals(ConfigurationReloadResult.Failed(1, "CONFIG_APPLY"), failure)
        assertSame(before, reloadable.snapshot)
        assertEquals("8101", reloadable.snapshot.values["PORT"])

        val invalid = reloadable.tryReload { throw InvalidSetting("RESTART_REQUIRED") }
        assertEquals(ConfigurationReloadResult.Failed(1, "RESTART_REQUIRED"), invalid)
        assertSame(before, reloadable.snapshot)

        var appliedRevision = 0L
        val updated = reloadable.tryReload { next -> appliedRevision = next.revision }
        assertEquals(2L, appliedRevision)
        assertEquals(2, reloadable.snapshot.revision)
        assertEquals("8102", reloadable.snapshot.values["PORT"])
        assertTrue(updated is ConfigurationReloadResult.Updated)
    }

    @Test
    fun pollingReloadsOnIntervalContinuesAfterFailureAndStopsWhenCancelled() = runTest {
        val files = mutableMapOf("app.yaml" to validYaml(8101))
        val reloadable = reloadable(files)
        val seen = mutableListOf<Long>()
        val failures = mutableListOf<String>()
        val job = reloadable.startPolling(
            backgroundScope, intervalMillis = 100, onFailure = { failures += it.key },
        ) { seen += it.revision }
        runCurrent()
        assertTrue(seen.isEmpty())
        assertEquals(1, reloadable.snapshot.revision)

        files["app.yaml"] = validYaml(8102)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(2, reloadable.snapshot.revision)
        assertEquals(listOf(2L), seen)

        files["app.yaml"] = "kotandem: {server: {port: not-a-number}}"
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("PORT"), failures)
        assertEquals(2, reloadable.snapshot.revision)

        files["app.yaml"] = validYaml(8103)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(3, reloadable.snapshot.revision)
        assertEquals(listOf(2L, 3L), seen)

        job.cancelAndJoin()
        files["app.yaml"] = validYaml(8104)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(3, reloadable.snapshot.revision)
    }

    @Test
    fun pollingOnlyReportsDeclaredFieldsAndKnownFailureCodes() = runTest {
        val files = mutableMapOf("app.yaml" to validYaml(8101))
        val source = reloadable(files)
        val failures = mutableListOf<String>()
        val job = source.startPolling(backgroundScope, 100, onFailure = { failures += it.key }) {
            throw InvalidSetting("PRIVATE_TOKEN_VALUE")
        }
        files["app.yaml"] = validYaml(8102)
        advanceTimeBy(201)
        job.cancelAndJoin()
        assertEquals(listOf("CONFIG"), failures)
        assertEquals(1, source.snapshot.revision)
    }

    @Test
    fun environmentProfilesAreReevaluatedWithoutMutatingExistingSettings() = runTest {
        val files = mutableMapOf(
            "app.yaml" to "kotandem: {application: {environment: development}, server: {port: 8101}}",
            "app-development.yaml" to "kotandem: {server: {port: 8102}}",
            "app-local.yaml" to "kotandem: {server: {port: 8103}}",
            "app-production.yaml" to "kotandem: {server: {port: 8104}}",
        )
        val env = mutableMapOf<String, String>()
        val reloadable = reloadable(files, env)
        assertEquals("development", reloadable.snapshot.environment)
        assertEquals("8103", reloadable.snapshot.values["PORT"])
        val original = ServerSettings(reloadable.snapshot.configuration)
        assertEquals(8103, original.port)

        env["KOTANDEM_PORT"] = "9999"
        assertEquals("8103", reloadable.snapshot.configuration["PORT"])
        assertEquals("8103", reloadable.snapshot.values["PORT"])
        env.remove("KOTANDEM_PORT")
        env["KOTANDEM_ENV"] = "production"
        val changed = reloadable.tryReload()
        assertTrue(changed is ConfigurationReloadResult.Updated)
        assertEquals("production", reloadable.snapshot.environment)
        assertEquals("8104", reloadable.snapshot.values["PORT"])
        assertEquals(8103, original.port)
        assertEquals(2, reloadable.snapshot.revision)

        files["app-production.yaml"] =
            "kotandem: {application: {environment: development}, server: {port: 8105}}"
        val rejected = reloadable.tryReload()
        assertTrue(rejected is ConfigurationReloadResult.Failed)
        assertEquals("ENV", rejected.key)
        assertEquals(2, reloadable.snapshot.revision)
        assertEquals("8104", reloadable.snapshot.values["PORT"])
        assertEquals("production", reloadable.snapshot.environment)
    }

    @Test
    fun defaultFileMayBeAbsentInitiallyButLaterDisappearanceFails() = runTest {
        val files = mutableMapOf<String, String>()
        val reloadable = ReloadableConfiguration.load(
            fields = fields,
            environment = emptyMap<String, String>()::get,
            defaultPath = "config/application.yaml",
            read = files::get,
            validate = { ServerSettings(it) },
        )
        assertEquals(1, reloadable.snapshot.revision)
        assertTrue(reloadable.snapshot.values.isEmpty())
        files["config/application.yaml"] = validYaml(8101)
        assertTrue(reloadable.tryReload { error("Not applied") } is ConfigurationReloadResult.Failed)
        files.clear()
        assertEquals(ConfigurationReloadResult.Unchanged(1), reloadable.tryReload())
        files["config/application.yaml"] = validYaml(8101)
        assertTrue(reloadable.tryReload() is ConfigurationReloadResult.Updated)
        assertEquals(2, reloadable.snapshot.revision)
        assertEquals("8101", reloadable.snapshot.values["PORT"])

        files.remove("config/application.yaml")
        val rejected = reloadable.tryReload()
        assertTrue(rejected is ConfigurationReloadResult.Failed)
        assertEquals("CONFIG_FILE", rejected.key)
        assertEquals(2, reloadable.snapshot.revision)
        assertEquals("8101", reloadable.snapshot.values["PORT"])
    }

    @Test
    fun concurrentReloadsAreSerializedAndNotifyOnlyOnce() = runTest {
        val files = mutableMapOf("app.yaml" to validYaml(8101))
        val reloadable = reloadable(files)
        files["app.yaml"] = validYaml(8102)
        val results = List(24) { async(Dispatchers.Default) { reloadable.tryReload() } }.awaitAll()
        assertEquals(1, results.count { it is ConfigurationReloadResult.Updated })
        assertEquals(23, results.count { it is ConfigurationReloadResult.Unchanged })
        assertEquals(2, reloadable.snapshot.revision)
        assertEquals("8102", reloadable.snapshot.values["PORT"])
        assertTrue(reloadable.tryReload() is ConfigurationReloadResult.Unchanged)
        assertTrue(reloadable.snapshot.revision == 2L)
    }

    @Test
    fun failuresOnlyExposeSafeFieldKeysAndNeverCredentials() = runTest {
        val secret = "s3cret-token-value"
        val files = mutableMapOf(
            "app.yaml" to """
                kotandem:
                  server:
                    port: 8101
                  auth:
                    token: ${'$'}{DEMO_TOKEN}
                  datasource:
                    default:
                      username: $secret
            """.trimIndent(),
        )
        val env = mutableMapOf("DEMO_TOKEN" to secret)
        var failValidation = false
        var failureKey = "CONFIG"
        val reloadable = reloadable(files, env) { source ->
            if (failValidation) throw InvalidSetting(failureKey)
            ServerSettings(source)
        }
        assertEquals(secret, reloadable.snapshot.values["TOKEN"])
        assertEquals(secret, reloadable.snapshot.values["PG_USERNAME"])

        files["app.yaml"] =
            "kotandem:\n  server:\n    port: 8101\n    unknownField: $secret\n  auth:\n    token: ${'$'}{DEMO_TOKEN}"
        val unknown = reloadable.tryReload()
        assertTrue(unknown is ConfigurationReloadResult.Failed)
        assertEquals("CONFIG_KEY", unknown.key)
        assertFalse(secret in unknown.toString())

        files["app.yaml"] = "kotandem:\n  server:\n    port: $secret\n  auth:\n    token: ${'$'}{DEMO_TOKEN}"
        val invalid = reloadable.tryReload()
        assertTrue(invalid is ConfigurationReloadResult.Failed)
        assertEquals("PORT", invalid.key)
        assertFalse(secret in invalid.toString())

        failValidation = true
        failureKey = "not a key $secret"
        files["app.yaml"] =
            "kotandem:\n  server:\n    port: 8101\n  auth:\n    token: ${'$'}{DEMO_TOKEN}\n  datasource:\n    default:\n      username: $secret"
        val rejected = reloadable.tryReload()
        assertTrue(rejected is ConfigurationReloadResult.Failed)
        assertEquals("CONFIG", rejected.key)
        assertFalse(secret in rejected.toString())
        val error = assertFailsWith<InvalidSetting> { reloadable.reload() }
        assertEquals("CONFIG", error.key)
        assertFalse(secret in error.message.orEmpty())
        assertEquals(1, reloadable.snapshot.revision)
        assertEquals(secret, reloadable.snapshot.values["TOKEN"])
        failValidation = false

        files["app.yaml"] =
            "kotandem:\n  server:\n    port: 8101\n  auth:\n    token: ${'$'}{MISSING}"
        val missing = reloadable.tryReload()
        assertTrue(missing is ConfigurationReloadResult.Failed)
        assertEquals("TOKEN", missing.key)
        assertFalse(secret in missing.toString())
    }
}
