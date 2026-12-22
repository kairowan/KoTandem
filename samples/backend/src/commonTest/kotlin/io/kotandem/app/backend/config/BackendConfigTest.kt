package io.kotandem.app.backend.config

import io.kotandem.config.source.ServerSettings
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: BackendConfigTest
 * Description: 验证环境隔离、端口覆盖、组合校验和配置输出脱敏。
 */
class BackendConfigTest {
    private val token = "secret".repeat(8)

    private fun load(vararg values: Pair<String, String>, port: String? = null): BackendConfig {
        val settings = values.toMap()
        val source = Configuration { settings[it.removePrefix("KOTANDEM_")] }
        return BackendConfig(source, ServerSettings(source, port))
    }

    @Test
    fun otlpIsDisabledByDefaultAndDoesNotLeakEndpointIntoSummary() {
        assertNull(load("TOKEN" to token).otlp)
        val config = load("TOKEN" to token, "OTLP_ENDPOINT" to "http://127.0.0.1:4318")
        assertTrue(config.otlp != null)
        val summary = config.summary(emptyList())
        assertTrue(""""otlp":true""" in summary)
        assertFalse("127.0.0.1" in summary)
    }

    @Test
    fun overridesAreScopedAndFrozen() {
        assertEquals(8080, load("TOKEN" to token, "TEST_PORT" to "1").port)
        assertEquals(0, load("TOKEN" to token, "ENV" to "test").port)
        val values = arrayOf("ENV" to "test", "TOKEN" to token, "PORT" to "81", "TEST_PORT" to "82")
        assertEquals(82, load(*values).port)
        assertEquals(83, load(*values, port = "83").port)
        assertFailsWith<InvalidSetting> { load(*values, "TEST_PORT" to "") }
        assertFalse(token in load(*values).summary(emptyList()))
    }

    @Test
    fun productionRequiresAccountStorageAndRedactsPrivateFields() {
        val settings = arrayOf(
            "ENV" to "production", "PRODUCTION_POSTGRES" to "private-dsn",
            "REDIS_SOCKET" to "/private.sock", "REDIS_NAMESPACE" to "private",
        )
        val config = load(*settings)
        assertTrue(config.accounts)
        assertTrue(config.profileCache)
        val limitsOnly = load(*settings, "REDIS_PROFILE_CACHE" to "false")
        assertFalse(limitsOnly.profileCache)
        assertTrue(limitsOnly.redis != null)
        assertFalse("private" in limitsOnly.summary(emptyList()))
        assertFailsWith<InvalidSetting> { load(*settings, "REDIS_PROFILE_CACHE" to "off") }
        assertFalse("private" in config.summary(emptyList()))
        assertFailsWith<InvalidSetting> { load(*settings, "TOKEN" to token) }
        assertFailsWith<InvalidSetting> { load(*settings, "AUTH" to "demo") }
        assertFailsWith<InvalidSetting> { load("ENV" to "production") }
    }

    @Test
    fun rejectsInvalidRangesAndPartialConfigurations() {
        for (entry in listOf(
            "ENV" to "typo", "PORT" to "65536", "LOG_CAPACITY" to "0", "PG_POOL_SIZE" to "257",
            "MAX_REQUEST_BYTES" to "0", "PG_ACQUIRE_TIMEOUT_MS" to "-1", "POSTGRES" to "",
            "PG_MONITORING_ENABLED" to "yes", "PG_SLOW_QUERY_MS" to "-1",
            "PG_TRACE_TRANSACTIONS" to "1", "PG_LOG_STATEMENTS" to "private",
            "PG_TRANSACTION_TIMEOUT_MS" to "-1",
            "PG_IDLE_TIMEOUT_MS" to "-1", "PG_MAX_LIFETIME_MS" to "2147483648",
            "REDIS_SOCKET" to "/alone", "REDIS_NAMESPACE" to "alone", "AUTH" to "unknown",
        )) {
            val failure = assertFailsWith<InvalidSetting> { load("TOKEN" to token, entry) }
            assertFalse(token in failure.toString())
        }
    }
}
