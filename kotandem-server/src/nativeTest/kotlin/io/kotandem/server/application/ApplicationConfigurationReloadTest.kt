package io.kotandem.server.application

import io.kotandem.config.source.ConfigurationReloadResult
import io.kotandem.config.source.ReloadableConfiguration
import io.kotandem.config.source.ServerSettings
import io.kotandem.config.source.serverFields
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Resource
import io.kotandem.core.lifecycle.resource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Project Name: KoTandem
 * Class Name: ApplicationConfigurationReloadTest
 * Description: 验证正式应用入口的可重载配置在提交前运行应用回调，失败时保留旧快照。
 */
class ApplicationConfigurationReloadTest {
    private fun yaml(port: Int): String = "kotandem: {server: {port: $port, maxRequestBytes: 65536}}"

    @Test
    fun applyFailureKeepsOldSnapshotAndSuccessfulReloadPublishesNewConfiguration(): Unit = runBlocking {
        val files = mutableMapOf("app.yaml" to yaml(8101))
        val reloadable = ReloadableConfiguration.load(
            fields = serverFields,
            environment = { null },
            path = "app.yaml",
            read = files::get,
        )
        val scope = CoroutineScope(Job())
        val app = KoTandemApplication(
            reloadable.snapshot.configuration,
            ServerSettings(reloadable.snapshot.configuration),
            scope,
        ).also { it.attachReloadable(reloadable) }
        try {
            files["app.yaml"] = yaml(8102)
            val failed = app.tryReloadConfiguration { error("rebuild failed") }
            assertEquals(ConfigurationReloadResult.Failed(1, "CONFIG_APPLY"), failed)
            assertEquals(1, app.configurationRevision)
            assertEquals("8101", app.configuration["PORT"])

            val updated = app.tryReloadConfiguration { next -> assertEquals("8102", next.configuration["PORT"]) }
            assertTrue(updated is ConfigurationReloadResult.Updated)
            assertEquals(2, app.configurationRevision)
            assertEquals("8102", app.configuration["PORT"])
            assertSame(reloadable.snapshot, updated.snapshot)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun watchedConfigurationPublishesChangesDuringNormalLaunch(): Unit = runBlocking {
        val files = mutableMapOf("app.yaml" to yaml(8101))
        val reloadable = ReloadableConfiguration.load(
            fields = serverFields, environment = { null }, path = "app.yaml", read = files::get,
        )
        val app = KoTandemApplication(
            reloadable.snapshot.configuration, ServerSettings(reloadable.snapshot.configuration), this,
        ).also { it.attachReloadable(reloadable) }
        val applied = CompletableDeferred<Long>()
        app.watchConfiguration(20) { applied.complete(it.revision) }
        files["app.yaml"] = yaml(8103)
        app.start { withTimeout(5_000) { applied.await() } }
        app.launch(checkOnly = false)
        assertEquals(2, app.configurationRevision)
        assertEquals("8103", app.configuration["PORT"])
    }

    @Test
    fun watchedConfigurationPollsAfterStartAndStopsWithApplication(): Unit = runBlocking {
        val files = mutableMapOf("app.yaml" to yaml(8101))
        val reloadable = ReloadableConfiguration.load(
            fields = serverFields,
            environment = { null },
            path = "app.yaml",
            read = files::get,
        )
        val app = KoTandemApplication(
            reloadable.snapshot.configuration,
            ServerSettings(reloadable.snapshot.configuration),
            this,
        ).also { it.attachReloadable(reloadable) }
        val applied = CompletableDeferred<Long>()
        val events = mutableListOf<String>()
        app.resources {
            register(ModuleKey<Resource>("watched")) {
                resource(
                    start = {
                        delay(60)
                        events += "ready"
                    },
                    close = { events += "close" },
                )
            }
        }
        app.watchConfiguration(intervalMillis = 20) {
            events += "apply"
            applied.complete(it.revision)
            try {
                awaitCancellation()
            } finally {
                events += "cancel"
            }
        }
        files["app.yaml"] = yaml(8103)
        app.start { withTimeout(5_000) { applied.await() } }
        app.launch(checkOnly = false)
        assertEquals(listOf("ready", "apply", "cancel", "close"), events)
        assertEquals(1, app.configurationRevision)
        assertEquals("8101", app.configuration["PORT"])
    }
}
