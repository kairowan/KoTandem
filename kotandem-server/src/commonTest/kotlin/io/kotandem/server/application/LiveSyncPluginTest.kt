package io.kotandem.server.application

import io.kotandem.config.source.ServerSettings
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.sync.subscription.Change
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: LiveSyncPluginTest
 * Description: 验证 LiveSyncPlugin 配置预检、LiveTopic 游标增量、窗口溢出自动快照降级与流式唤醒关闭。
 */
class LiveSyncPluginTest {
    private fun testConfig(): Configuration = Configuration { key ->
        if (key == "KOTANDEM_ENV") "test" else null
    }

    @Test
    fun deliversSnapshotIncrementalAndFallbackSnapshotWhenLagging() = runTest {
        val topic = LiveTopic<String>("orders", historyLimit = 2)
        assertNull(topic.latest())
        assertNull(topic.nextChange(null))

        assertEquals(1L, topic.publish("v1"))
        assertEquals(2L, topic.publish("v2"))
        assertEquals(3L, topic.publish("v3"))

        // 首次连接（after = null）返回最新快照。
        assertEquals(Change(3L, "v3", snapshot = true), topic.nextChange(null))
        // 游标 2 在历史窗口 [2, 3] 内，精确返回增量 3。
        assertEquals(Change(3L, "v3", snapshot = false), topic.nextChange(2L))
        // 游标已追平最新值返回 null。
        assertNull(topic.nextChange(3L))
        // 游标 0 落后于窗口 [2, 3]，自动降级返回最新快照 3，避免客户端死等缺口。
        assertEquals(Change(3L, "v3", snapshot = true), topic.nextChange(0L))

        val collected = async { topic.asChangeFlow(after = 2L).take(2).toList() }
        assertEquals(4L, topic.publish("v4"))
        assertEquals(
            listOf(
                Change(3L, "v3", snapshot = false),
                Change(4L, "v4", snapshot = false),
            ),
            collected.await(),
        )
        topic.close()
        assertNull(topic.awaitNextChange(4L))
    }

    @Test
    fun pluginValidatesHistoryLimitProvidesHubAndClosesTopicsOnShutdown() = runTest {
        val scope = CoroutineScope(Job())
        try {
            val badApp = KoTandemApplication(testConfig(), ServerSettings(testConfig()), scope)
            badApp.install(LiveSyncPlugin) { defaultHistoryLimit = 0 }
            badApp.start { error("must not run") }
            assertFailsWith<InvalidSetting> { badApp.launch(checkOnly = true) }

            val app = KoTandemApplication(testConfig(), ServerSettings(testConfig()), scope)
            app.install(LiveSyncPlugin) { defaultHistoryLimit = 16 }
            lateinit var topic: LiveTopic<String>
            app.start {
                val hub = this[LiveSyncHubKey]
                topic = hub.topic("profile")
                assertEquals(1L, topic.publish("ready"))
                assertTrue("profile" in hub.topicNames())
            }
            app.launch(checkOnly = false)
            // 应用关闭后 LiveSyncHub 已自动关闭全部主题。
            assertNull(topic.awaitNextChange(1L))
        } finally {
            scope.cancel()
        }
    }
}
