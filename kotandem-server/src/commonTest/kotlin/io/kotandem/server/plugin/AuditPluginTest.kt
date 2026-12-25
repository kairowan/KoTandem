package io.kotandem.server.plugin

import io.kotandem.config.source.ServerSettings
import io.kotandem.core.audit.AuditResult
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import io.kotandem.server.application.KoTandemApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: AuditPluginTest
 * Description: 验证 AuditPlugin 的离线配置预检、AuditLogKey 依赖注入与有界内存审计出口。
 */
class AuditPluginTest {
    private fun testConfig(): Configuration = Configuration { key ->
        if (key == "KOTANDEM_ENV") "test" else null
    }

    @Test
    fun validatesBufferCapacityAndProvidesAuditLog() = runTest {
        val scope = CoroutineScope(Job())
        try {
            val badApp = KoTandemApplication(testConfig(), ServerSettings(testConfig()), scope)
            badApp.install(AuditPlugin) { inMemoryCapacity = 0 }
            badApp.start { error("must not run") }
            assertFailsWith<InvalidSetting> { badApp.launch(checkOnly = true) }

            val sink = InMemoryAuditSink(capacity = 2)
            val app = KoTandemApplication(testConfig(), ServerSettings(testConfig()), scope)
            app.install(AuditPlugin) {
                this.sink = sink
                auditRequests = true
            }
            app.start {
                val log = this[AuditLogKey]
                log.record("order.create", AuditResult.SUCCESS, targetType = "order")
                log.record("order.pay", AuditResult.SUCCESS, targetType = "order")
                log.record("order.ship", AuditResult.FAILURE, targetType = "order")
            }
            app.launch(checkOnly = false)

            val recorded = sink.snapshot()
            assertEquals(listOf("order.pay", "order.ship"), recorded.map { it.action })
            assertEquals(listOf(AuditResult.SUCCESS, AuditResult.FAILURE), recorded.map { it.result })
        } finally {
            scope.cancel()
        }
    }
}
