package io.kotandem.config.monitoring

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: OtlpSettingsTest
 * Description: 验证 OTLP 配置的启用条件、端点校验、默认预算和非法范围拒绝。
 */
class OtlpSettingsTest {
    private fun settings(vararg values: Pair<String, String>): OtlpSettings? {
        val source = Configuration { key ->
            values.firstOrNull { it.first == key.removePrefix("KOTANDEM_") }?.second
        }
        return OtlpSettings.from(source)
    }

    @Test
    fun disabledWithoutEndpointAndRejectsPartialConfiguration() {
        assertNull(settings())
        val failure = assertFailsWith<InvalidSetting> { settings("OTLP_INTERVAL_MS" to "1000") }
        assertEquals("OTLP_ENDPOINT", failure.key)
    }

    @Test
    fun endpointEnablesValidatedDefaultsAndOverrides() {
        val defaults = checkNotNull(settings("OTLP_ENDPOINT" to "http://127.0.0.1:4318"))
        assertEquals(15_000, defaults.intervalMillis)
        assertEquals(8, defaults.queueCapacity)
        assertEquals(3, defaults.maxAttempts)
        assertEquals(250, defaults.retryBackoffMillis)
        assertEquals(5_000, defaults.maxRetryBackoffMillis)
        assertEquals(5_000, defaults.shutdownTimeoutMillis)

        val configured = checkNotNull(
            settings(
                "OTLP_ENDPOINT" to "https://collector.example.test",
                "OTLP_INTERVAL_MS" to "2500",
                "OTLP_QUEUE_CAPACITY" to "16",
                "OTLP_MAX_ATTEMPTS" to "4",
                "OTLP_RETRY_BACKOFF_MS" to "500",
                "OTLP_MAX_RETRY_BACKOFF_MS" to "3000",
                "OTLP_SHUTDOWN_TIMEOUT_MS" to "2000",
            ),
        )
        assertEquals(2_500, configured.intervalMillis)
        assertEquals(16, configured.queueCapacity)
        assertEquals(4, configured.maxAttempts)
        assertEquals(500, configured.retryBackoffMillis)
        assertEquals(3_000, configured.maxRetryBackoffMillis)
        assertEquals(2_000, configured.shutdownTimeoutMillis)
    }

    @Test
    fun rejectsInvalidEndpointAndBudgets() {
        for (endpoint in listOf("ftp://128.1.1.1", "http://bad host", "https://collector\n.invalid")) {
            val failure = assertFailsWith<InvalidSetting> { settings("OTLP_ENDPOINT" to endpoint) }
            assertEquals("OTLP_ENDPOINT", failure.key)
        }
        for ((key, value) in listOf(
            "OTLP_INTERVAL_MS" to "0",
            "OTLP_QUEUE_CAPACITY" to "2048",
            "OTLP_MAX_ATTEMPTS" to "17",
            "OTLP_RETRY_BACKOFF_MS" to "-1",
            "OTLP_MAX_RETRY_BACKOFF_MS" to "60001",
            "OTLP_SHUTDOWN_TIMEOUT_MS" to "0",
        )) {
            val failure = assertFailsWith<InvalidSetting> {
                settings("OTLP_ENDPOINT" to "http://127.0.0.1:4318", key to value)
            }
            assertEquals(key, failure.key)
        }
        val inverted = assertFailsWith<InvalidSetting> {
            settings(
                "OTLP_ENDPOINT" to "http://127.0.0.1:4318",
                "OTLP_RETRY_BACKOFF_MS" to "5000",
                "OTLP_MAX_RETRY_BACKOFF_MS" to "1001",
            )
        }
        assertEquals("OTLP_MAX_RETRY_BACKOFF_MS", inverted.key)
    }
}
