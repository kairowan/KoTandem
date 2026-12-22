package io.kotandem.server.application

import io.kotandem.config.source.ServerSettings
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel

/**
 * Project Name: KoTandem
 * Class Name: ApplicationServerDslTest
 * Description: 验证启动前 server DSL 覆盖有效、非法值复用配置校验且不能重复配置。
 */
class ApplicationServerDslTest {
    private fun configuration() = Configuration { key ->
        if (key == "KOTANDEM_ENV") "test" else null
    }

    @Test
    fun serverBlockOverridesValidatedSettings() {
        val config = configuration()
        val initial = ServerSettings(config)
        assertEquals(0, initial.port)
        val scope = CoroutineScope(Job())
        try {
            val app = KoTandemApplication(config, initial, scope)
            app.server {
                host = "0.0.0.0"
                port = 18080
                maxRequestBytes = 4096
                maxRequests = 9
                maxPendingRequests = 2
                maxSubscriptions = 7
                maxSubscriptionsPerUser = 3
                requestTimeoutMillis = 5000
                queueTimeoutMillis = 100
            }
            assertEquals("0.0.0.0", app.server.host)
            assertEquals(18080, app.server.port)
            assertEquals(4096, app.server.maxRequestBytes)
            assertEquals(9, app.server.maxRequests)
            assertEquals(2, app.server.maxPendingRequests)
            assertEquals(7, app.server.maxSubscriptions)
            assertEquals(3, app.server.maxSubscriptionsPerUser)
            assertEquals(5000, app.server.requestTimeoutMillis)
            assertEquals(100, app.server.queueTimeoutMillis)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun invalidValueReusesConfigurationValidationAndDuplicateBlockIsRejected() {
        val config = configuration()
        val scope = CoroutineScope(Job())
        try {
            val app = KoTandemApplication(config, ServerSettings(config), scope)
            assertFailsWith<InvalidSetting> { app.server { host = "bad host" } }
            app.server { port = 18081 }
            assertFailsWith<IllegalStateException> { app.server { port = 18082 } }
            assertEquals(18081, app.server.port)
        } finally {
            scope.cancel()
        }
    }
}
