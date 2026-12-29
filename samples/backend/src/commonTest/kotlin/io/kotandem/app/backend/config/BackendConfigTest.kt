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
    fun rustWorkerCountIsBoundedAndRequiresRestart() {
        val common = mapOf("TOKEN" to token, "POSTGRES" to "sample", "POOL_RELOAD_INTERVAL_MS" to "100")
        val original = load(*common.toList().toTypedArray())
        assertEquals(2, original.rustWorkers)
        for (n in 1..4) assertEquals(n, load("TOKEN" to token, "RUST_WORKERS" to n.toString()).rustWorkers)
        for (value in listOf("0", "5", "1.5", "")) {
            val error = assertFailsWith<InvalidSetting> { load("TOKEN" to token, "RUST_WORKERS" to value) }
            assertEquals("RUST_WORKERS", error.key)
        }
        val changed = common + ("RUST_WORKERS" to "4")
        val next = Configuration { changed[it.removePrefix("KOTANDEM_")] }
        assertEquals("CONFIG_RESTART_REQUIRED", assertFailsWith<InvalidSetting> { original.reloadPool(next) }.key)
    }

    @Test
    fun nativeGcTriggerIsValidatedAndRequiresRestart() {
        assertEquals(60, load("TOKEN" to token).gcTriggerPercent)
        for (value in listOf(51, 90, 100)) {
            assertEquals(value, load("TOKEN" to token, "GC_TRIGGER_PERCENT" to value.toString()).gcTriggerPercent)
        }
        for (value in listOf("50", "101", "0.6", "")) {
            val error = assertFailsWith<InvalidSetting> { load("TOKEN" to token, "GC_TRIGGER_PERCENT" to value) }
            assertEquals("GC_TRIGGER_PERCENT", error.key)
        }
        val common = mapOf("TOKEN" to token, "POSTGRES" to "sample", "POOL_RELOAD_INTERVAL_MS" to "100")
        val changed = common + ("GC_TRIGGER_PERCENT" to "90")
        val next = Configuration { changed[it.removePrefix("KOTANDEM_")] }
        val config = load(*common.toList().toTypedArray())
        assertEquals("CONFIG_RESTART_REQUIRED", assertFailsWith<InvalidSetting> { config.reloadPool(next) }.key)
    }

    @Test
    fun profileTransactionReuseIsPostgresOnlyAndRequiresRestart() {
        val key = "PG_REUSE_PROFILE_TRANSACTION"
        val common = mapOf("TOKEN" to token, "POSTGRES" to "sample", "POOL_RELOAD_INTERVAL_MS" to "100")
        val config = load(*common.toList().toTypedArray())
        assertFalse(config.database.reuseProfileTransaction)
        val changed = common + (key to "true")
        val enabled = load(*changed.toList().toTypedArray())
        assertTrue(enabled.database.reuseProfileTransaction)
        assertTrue("\"pg_reuse_profile_transaction\":true" in enabled.summary(emptyList()))
        val next = Configuration { changed[it.removePrefix("KOTANDEM_")] }
        assertEquals("CONFIG_RESTART_REQUIRED", assertFailsWith<InvalidSetting> { config.reloadPool(next) }.key)
        assertEquals(key, assertFailsWith<InvalidSetting> { load("TOKEN" to token, key to "true") }.key)
        assertEquals(key, assertFailsWith<InvalidSetting> { load(*common.toList().toTypedArray(), key to "yes") }.key)
    }

    @Test
    fun preparedProfileWritesRequireSessionReuseAndRestart() {
        val key = "PG_PREPARE_PROFILE_TRANSACTION"
        val common = mapOf("TOKEN" to token, "POSTGRES" to "sample", "POOL_RELOAD_INTERVAL_MS" to "100")
        val reuse = common + ("PG_REUSE_PROFILE_TRANSACTION" to "true")
        val original = load(*reuse.toList().toTypedArray())
        assertFalse(original.database.prepareProfileTransaction)
        val prepared = reuse + (key to "true")
        assertTrue(load(*prepared.toList().toTypedArray()).database.prepareProfileTransaction)
        val combine = "PG_COMBINE_PROFILE_RENAME"
        val combined = prepared + (combine to "true")
        val test = load(*combined.toList().toTypedArray(), "ENV" to "test").database
        assertTrue(test.combineProfileRename && test.prepareProfileTransaction)
        assertEquals(combine, assertFailsWith<InvalidSetting> { load(*combined.toList().toTypedArray()) }.key)
        val next = Configuration { prepared[it.removePrefix("KOTANDEM_")] }
        assertEquals("CONFIG_RESTART_REQUIRED", assertFailsWith<InvalidSetting> { original.reloadPool(next) }.key)
        for (invalid in listOf(common + (key to "true"), reuse + (key to "invalid"))) {
            assertEquals(key, assertFailsWith<InvalidSetting> { load(*invalid.toList().toTypedArray()) }.key)
        }
    }

    @Test
    fun driverSelectionIsOfflineAndRejectsMixedConnectionFields() {
        val sqlite = arrayOf("PG_DRIVER" to "sqlite", "PG_DATABASE" to "/private-marker/local.db")
        val embedded = load("TOKEN" to token, *sqlite)
        assertEquals(BackendDriver.SQLITE, embedded.database.driver)
        assertEquals(1, embedded.database.pool.poolSize)
        assertFalse("private-marker" in embedded.summary(emptyList()))
        assertFailsWith<InvalidSetting> { load("TOKEN" to token, *sqlite, "PG_HOST" to "localhost") }
        assertFailsWith<InvalidSetting> { load("TOKEN" to token, *sqlite, "POSTGRES" to "private-marker") }
        assertFailsWith<InvalidSetting> { load("TOKEN" to token, *sqlite, "PG_DATABASE" to ":memory:") }
        val mysql = arrayOf(
            "ENV" to "production", "PG_DRIVER" to "mysql", "PG_DATABASE" to "sample_db",
            "PG_HOST" to "127.0.0.1", "PG_USERNAME" to "private-marker", "PG_PASSWORD" to "private-marker",
        )
        val remote = load(*mysql)
        assertTrue(remote.accounts)
        assertEquals(BackendDriver.MYSQL, remote.database.driver)
        assertEquals(3306, remote.database.port)
        assertFalse("private-marker" in remote.summary(emptyList()))
        assertFailsWith<InvalidSetting> { load(*mysql, "PG_PORT" to "0") }
        assertFailsWith<InvalidSetting> { load(*mysql, "PG_DATABASE" to "bad.name") }
        assertFailsWith<InvalidSetting> { load(*mysql, "PG_USERNAME" to "") }
        assertFailsWith<InvalidSetting> { load(*mysql, "PG_DRIVER" to "unknown") }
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
    fun reloadAcceptsOnlyValidatedOtlpEndpointChanges() {
        val common = mapOf("TOKEN" to token, "OTLP_RELOAD_INTERVAL_MS" to "100")
        val config = load(*common.toList().toTypedArray(), "OTLP_ENDPOINT" to "http://localhost:4318")
        fun next(endpoint: String, vararg overrides: Pair<String, String>): Configuration {
            val settings = common + ("OTLP_ENDPOINT" to endpoint) + overrides
            return Configuration { settings[it.removePrefix("KOTANDEM_")] }
        }
        val endpoint = "https://collector.local:4318"
        assertEquals(endpoint, config.reloadedEndpoint(next(endpoint)))
        for (bad in listOf("http://", "http://host:0", "https://private@host", "http://host:65536")) {
            assertEquals("OTLP_ENDPOINT", assertFailsWith<InvalidSetting> { config.reloadedEndpoint(next(bad)) }.key)
        }
        val runtimeChange = next(endpoint, "GC_TRIGGER_PERCENT" to "90")
        assertFailsWith<InvalidSetting> { config.reloadedEndpoint(runtimeChange) }
        val mixed = next(endpoint, "PG_POOL_SIZE" to "8")
        assertEquals("CONFIG_RESTART_REQUIRED", assertFailsWith<InvalidSetting> { config.reloadedEndpoint(mixed) }.key)
        assertFailsWith<InvalidSetting> { load("TOKEN" to token, "OTLP_RELOAD_INTERVAL_MS" to "100") }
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
        assertNull(config.profileInvalidationTopic)
        val enabled = "REDIS_PROFILE_INVALIDATION" to "true"
        val active = load(*settings, enabled, "REDIS_DATABASE" to "2")
        assertEquals("profile.invalidate.private.2", active.profileInvalidationTopic)
        assertFalse("private" in active.summary(emptyList()))
        assertFailsWith<InvalidSetting> { load(*settings, enabled, "REDIS_PROFILE_CACHE" to "false") }
        assertFailsWith<InvalidSetting> { load(*settings, "REDIS_PROFILE_INVALIDATION" to "private") }
        assertFailsWith<InvalidSetting> { load("TOKEN" to token, enabled) }
        assertFailsWith<InvalidSetting> {
            load("TOKEN" to token, enabled, "PG_DRIVER" to "sqlite", "PG_DATABASE" to "demo.db",
                "REDIS_SOCKET" to "/private.sock", "REDIS_NAMESPACE" to "private")
        }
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
