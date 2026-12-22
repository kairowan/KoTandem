package io.kotandem.config.source

import io.kotandem.config.cache.RedisSettings
import io.kotandem.config.cache.redisFields
import io.kotandem.config.database.PostgresSettings
import io.kotandem.config.database.postgresFields
import io.kotandem.core.config.InvalidSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: ConfigurationFilesTest
 * Description: 验证文件覆盖、密钥解析、端点校验和配置错误的脱敏行为。
 */
class ConfigurationFilesTest {
    private val fields = serverFields + postgresFields + redisFields
    private fun settings(files: Map<String, String>, env: Map<String, String> = emptyMap(), file: String = "app.yaml") =
        loadConfiguration(fields, env::get, file, read = files::get)

    @Test
    fun layersAndProfileSelectionAreDeterministic() {
        val files = mapOf(
            "app.yaml" to "kotandem: {server: {host: localhost, port: 1}}",
            "app-development.yaml" to "kotandem: {server: {port: 2}}",
            "app-local.yaml" to "kotandem: {server: {port: 3}}",
            "app-production.yaml" to "kotandem: {server: {port: 4}}",
        )
        assertEquals(2, ServerSettings(settings(files - "app-local.yaml")).port)
        assertEquals(3, ServerSettings(settings(files)).port)
        val env = mapOf("KOTANDEM_ENV" to "production")
        assertEquals(4, ServerSettings(settings(files, env)).port)
        assertEquals("localhost", ServerSettings(settings(files, env)).host)
        val general = env + ("KOTANDEM_PORT" to "5")
        assertEquals(5, ServerSettings(settings(files, general)).port)
        val scoped = settings(files, general + ("KOTANDEM_PRODUCTION_PORT" to "6"))
        assertEquals(6, ServerSettings(scoped).port)
        assertEquals(7, ServerSettings(scoped, "7").port)
    }

    @Test
    fun rejectsTyposAndSecretsWithoutEchoingInput() {
        for (text in listOf(
            "kotandem: {server: {prot: private}}",
            "kotandem: {server: {port: 8, port: 9}}",
            "kotandem: {auth: {token: private}}",
            "kotandem: {redis: {password: private}}",
            "kotandem: {server: {port: [private]}}",
            "kotandem: {server: {port: private",
        )) {
            val failure = assertFailsWith<InvalidSetting> { settings(mapOf("app.yaml" to text)) }
            assertFalse("private" in failure.toString())
        }
        assertFailsWith<InvalidSetting> { settings(emptyMap()) }
        assertFailsWith<InvalidSetting> { ServerSettings(settings(mapOf("app.yaml" to "kotandem: {server: {host: 999.0.0.1}}"))) }
    }

    @Test
    fun databaseMonitoringIsConfigurableWithoutActivatingStorage() {
        val yaml = """
            kotandem:
              datasource:
                default:
                  monitoring:
                    enabled: false
                    slowQueryMillis: 80
                    logStatements: true
                    traceTransactions: true
        """.trimIndent()
        val files = mapOf("app.yaml" to yaml)
        val config = PostgresSettings(settings(files))
        assertNull(config.connection)
        assertFalse(config.monitoringEnabled)
        assertEquals(80L, config.slowQueryMillis)
        assertEquals(true, config.logStatements)
        assertEquals(true, config.traceTransactions)
        val env = mapOf("KOTANDEM_PG_SLOW_QUERY_MS" to "0", "KOTANDEM_DEVELOPMENT_PG_MONITORING_ENABLED" to "true")
        val override = PostgresSettings(settings(files, env))
        assertEquals(true, override.monitoringEnabled)
        assertEquals(0L, override.slowQueryMillis)
    }

    @Test
    fun serverConcurrencyAndTimeoutSettingsAreValidatedOffline() {
        val yaml = """
            kotandem:
              server:
                concurrency:
                  maxRequests: 7
                  maxPendingRequests: 0
                  maxSubscriptions: 12
                  maxSubscriptionsPerUser: 2
                timeout:
                  requestMillis: 900
                  queueMillis: 0
        """.trimIndent()
        val server = ServerSettings(settings(mapOf("app.yaml" to yaml)))
        assertEquals(7, server.maxRequests)
        assertEquals(0, server.maxPendingRequests)
        assertEquals(12, server.maxSubscriptions)
        assertEquals(2, server.maxSubscriptionsPerUser)
        assertEquals(900, server.requestTimeoutMillis)
        assertEquals(0, server.queueTimeoutMillis)
        assertFailsWith<InvalidSetting> {
            ServerSettings(settings(mapOf("app.yaml" to "kotandem: {server: {concurrency: {maxRequests: 0}}}")))
        }
        assertFailsWith<InvalidSetting> {
            ServerSettings(settings(mapOf("app.yaml" to "kotandem: {server: {timeout: {requestMillis: 0}}}")))
        }
    }

    @Test
    fun poolSettingsAreIndependentAndDoNotEnablePostgres() {
        val yaml = "kotandem: {datasource: {default: {pool: {idleTimeoutMillis: 125, maxLifetimeMillis: 500}}}}"
        val files = mapOf("app.yaml" to yaml)
        val original = PostgresSettings(settings(files))
        assertNull(original.connection)
        assertEquals(125L, original.idleTimeoutMillis)
        assertEquals(500L, original.maxLifetimeMillis)
        val override = PostgresSettings(settings(files, mapOf(
            "KOTANDEM_PG_IDLE_TIMEOUT_MS" to "0", "KOTANDEM_DEVELOPMENT_PG_MAX_LIFETIME_MS" to "250",
        )))
        assertNull(override.connection)
        assertEquals(0L, override.idleTimeoutMillis)
        assertEquals(250L, override.maxLifetimeMillis)
    }

    @Test
    fun jsonAndSecretReferencesPreserveEscaping() {
        val file = """{"kotandem":{"datasource":{"default":{"host":"localhost","database":"db",
            "username":"member","password":"${'$'}{DB_SECRET}"}}}}"""
        val files = mapOf("app.json" to file)
        assertFailsWith<InvalidSetting> { PostgresSettings(settings(files, file = "app.json")) }
        val source = settings(files, mapOf("DB_SECRET" to "a'b\\c"), "app.json")
        assertEquals("host='localhost' port=5432 dbname='db' user='member' password='a\\'b\\\\c'", PostgresSettings(source).connection)
        val override = settings(files, mapOf("KOTANDEM_POSTGRES" to "override"), "app.json")
        assertEquals("override", PostgresSettings(override).connection)
    }

    @Test
    fun rejectsConflictingRedisTransportsAndSkipsDisabledCredentials() {
        val text = "kotandem: {redis: {host: localhost, namespace: app, socket: /tmp/socket}}"
        assertFailsWith<InvalidSetting> { RedisSettings.from(settings(mapOf("app.yaml" to text))) }
        val disabled = "kotandem:\n  redis:\n    enabled: false\n    password: \${REDIS_PASSWORD}"
        assertNull(RedisSettings.from(settings(mapOf("app.yaml" to disabled))))
    }
}
