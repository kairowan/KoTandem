package io.kotandem.declarative.runtime

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.scheduler.job.Job
import io.kotandem.scheduler.job.JobContext
import io.kotandem.scheduler.job.ScheduledJob
import io.kotandem.scheduler.trigger.JobTrigger
import io.kotandem.server.application.HealthPlugin
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.LiveSyncPlugin
import io.kotandem.server.application.runApplication
import io.kotandem.server.plugin.AuditPlugin
import io.kotandem.server.plugin.InMemoryAuditSink
import io.kotandem.sync.subscription.Change
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: OfficialPluginsTest
 * Description: 验证官方插件包（HealthPlugin、LiveSyncPlugin、AuditPlugin、SchedulerPlugin、DeclarativePlugin）的协同装配、离线预检与实时推送桥接。
 */
class OfficialPluginsTest {
    private fun testConfig(): Configuration = Configuration { key ->
        if (key == "KOTANDEM_ENV") "test" else null
    }

    @Test
    fun validatesSchedulerAndDeclarativeOfflineSettings() = runTest {
        assertFailsWith<InvalidSetting> {
            runApplication(testConfig(), checkOnly = true) {
                install(SchedulerPlugin) { maxConcurrency = 0 }
                start { error("must not run") }
            }
        }
        assertFailsWith<InvalidSetting> {
            runApplication(testConfig(), checkOnly = true) {
                install(DeclarativePlugin) { localCacheEntries = 0 }
                start { error("must not run") }
            }
        }
    }

    @Test
    fun wiresDeclarativeRuntimeWithAuditLiveSyncAndSchedulerPlugins() = runTest {
        val auditSink = InMemoryAuditSink()
        val jobRan = CompletableDeferred<Unit>()
        var publishedChange: Change<String>? = null
        runApplication(
            configuration = testConfig(),
            plugins = listOf(HealthPlugin, LiveSyncPlugin, AuditPlugin, SchedulerPlugin, DeclarativePlugin),
        ) {
            install(AuditPlugin) { sink = auditSink }
            install(SchedulerPlugin) {
                maxConcurrency = 2
                drainTimeoutMillis = 1_000L
                jobs {
                    schedule(
                        ScheduledJob(
                            id = "demo.once",
                            trigger = JobTrigger.FixedDelay(initialDelayMillis = 0L, delayMillis = 60_000L),
                            job = object : Job {
                                override suspend fun execute(context: JobContext) {
                                    jobRan.complete(Unit)
                                }
                            },
                        ),
                    )
                }
            }
            install(DeclarativePlugin) {
                localCacheEntries = 64
                useAuditPlugin = true
                useLiveSyncPlugin = true
            }
            start {
                val runtime = this[DeclarativeRuntimeKey]
                val hub = this[LiveSyncHubKey]
                val topic = hub.topic<String>("order:42")
                runtime.publishChange(runtime.publishTopic("order:", "42"), "paid")
                runtime.auditSuccess("order.pay", "order")
                publishedChange = topic.latest()
                jobRan.await()
            }
        }

        assertEquals(Change(1L, "paid", snapshot = true), publishedChange)
        assertEquals(listOf("order.pay"), auditSink.snapshot().map { it.action })
        assertTrue(jobRan.isCompleted)
    }
}
