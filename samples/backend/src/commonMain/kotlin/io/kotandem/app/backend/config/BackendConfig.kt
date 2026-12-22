package io.kotandem.app.backend.config

import io.kotandem.config.cache.RedisSettings
import io.kotandem.config.cache.redisFields
import io.kotandem.config.database.PostgresSettings
import io.kotandem.config.database.postgresFields
import io.kotandem.config.monitoring.OtlpSettings
import io.kotandem.config.monitoring.otlpFields
import io.kotandem.config.source.ServerSettings
import io.kotandem.config.source.demoToken
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val backendFields = postgresFields + redisFields + otlpFields + mapOf(
    "logging.capacity" to "LOG_CAPACITY",
    "auth.mode" to "AUTH",
    "redis.profileCache" to "REDIS_PROFILE_CACHE",
)

/**
 * Project Name: KoTandem
 * Class Name: BackendConfig
 * Description: 在创建资源前冻结后端配置并校验认证、数据库与缓存组合，禁止输出凭证。
 */
internal class BackendConfig(source: Configuration, val server: ServerSettings) {
    val environment = source.environment
    val port = server.port
    val datasource = PostgresSettings(source)
    val postgres = datasource.connection
    val redis = RedisSettings.from(source)
    val otlp = OtlpSettings.from(source)
    val profileCache = when (source["REDIS_PROFILE_CACHE"]) {
        null, "true" -> redis != null
        "false" -> false
        else -> throw InvalidSetting("REDIS_PROFILE_CACHE")
    }
    val logCapacity = source.integer("LOG_CAPACITY", 1..65536, 256)
    private val mode = source["AUTH"] ?: if (environment == "production") "accounts" else "demo"
    val accounts = mode == "accounts"

    val token = if (accounts) null else source.demoToken(server)

    init {
        if (mode !in setOf("accounts", "demo")) throw InvalidSetting("AUTH")
        if (accounts && source["TOKEN"] != null) throw InvalidSetting("TOKEN")
        if ((accounts || redis != null) && postgres == null) throw InvalidSetting("POSTGRES")
    }

    /** 只展示静态检查通过的非敏感字段，不连接数据库或加载驱动。 */
    fun summary(modules: List<String>): String = buildJsonObject {
        put("event", "config.valid")
        put("environment", environment)
        put("port", port)
        put("auth", mode)
        put("postgres", postgres != null)
        put("redis", redis != null)
        put("otlp", otlp != null)
        put("profile_cache", profileCache)
        put("max_request_bytes", server.maxRequestBytes)
        put("max_requests", server.maxRequests)
        put("max_pending_requests", server.maxPendingRequests)
        put("max_subscriptions", server.maxSubscriptions)
        put("max_subscriptions_per_user", server.maxSubscriptionsPerUser)
        put("request_timeout_ms", server.requestTimeoutMillis)
        put("queue_timeout_ms", server.queueTimeoutMillis)
        put("pg_pool_size", datasource.poolSize)
        put("pg_acquire_timeout_ms", datasource.acquireTimeoutMillis)
        put("pg_idle_timeout_ms", datasource.idleTimeoutMillis)
        put("pg_max_lifetime_ms", datasource.maxLifetimeMillis)
        put("pg_transaction_timeout_ms", datasource.transactionTimeoutMillis)
        put("pg_monitoring_enabled", datasource.monitoringEnabled)
        put("pg_slow_query_ms", datasource.slowQueryMillis)
        put("pg_log_statements", datasource.logStatements)
        put("pg_trace_transactions", datasource.traceTransactions)
        put("log_capacity", logCapacity)
        put("modules", JsonArray(modules.map { JsonPrimitive(it) }))
    }.toString()
}
