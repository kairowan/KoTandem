package io.kotandem.app.backend.config

import io.kotandem.config.cache.RedisSettings
import io.kotandem.config.cache.redisFields
import io.kotandem.config.database.postgresFields
import io.kotandem.config.monitoring.OtlpSettings
import io.kotandem.config.monitoring.otlpFields
import io.kotandem.config.source.ServerSettings
import io.kotandem.config.source.demoToken
import io.kotandem.config.source.serverFields
import io.kotandem.config.source.validHost
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val backendFields = postgresFields + redisFields + otlpFields + mapOf(
    "datasource.default.combineProfileRename" to "PG_COMBINE_PROFILE_RENAME",
    "datasource.default.prepareProfileTransaction" to "PG_PREPARE_PROFILE_TRANSACTION",
    "datasource.default.reuseProfileTransaction" to "PG_REUSE_PROFILE_TRANSACTION",
    "datasource.default.pool.reloadIntervalMillis" to "POOL_RELOAD_INTERVAL_MS",
    "monitoring.otlp.reloadIntervalMillis" to "OTLP_RELOAD_INTERVAL_MS",
    "files.directory" to "FILE_DIRECTORY",
    "logging.capacity" to "LOG_CAPACITY",
    "runtime.gcTriggerPercent" to "GC_TRIGGER_PERCENT",
    "runtime.rustWorkers" to "RUST_WORKERS",
    "auth.mode" to "AUTH",
    "redis.profileCache" to "REDIS_PROFILE_CACHE",
    "redis.profileInvalidation" to "REDIS_PROFILE_INVALIDATION",
)

/**
 * Project Name: KoTandem
 * Class Name: BackendConfig
 * Description: 在创建资源前冻结后端配置并校验认证、数据库与缓存组合，禁止输出凭证。
 */
internal class BackendConfig(private val source: Configuration, val server: ServerSettings) {
    val environment = source.environment
    val port = server.port
    val fileDirectory = source["FILE_DIRECTORY"]?.also {
        if (!it.startsWith('/') || it.trim('/').isBlank() || it.any { c -> c.isISOControl() } ||
            it.split('/').any { part -> part == "." || part == ".." }
        ) throw InvalidSetting("FILE_DIRECTORY")
    }
    val database = BackendDatabase(source)
    private val datasource = database.pool
    val postgres = database.postgres
    val redis = RedisSettings.from(source)
    val otlp = OtlpSettings.from(source)
    val reloadIntervalMillis = source.integer("OTLP_RELOAD_INTERVAL_MS", 0..3_600_000, 0)
    val poolReloadMillis = source.integer("POOL_RELOAD_INTERVAL_MS", 0..3_600_000, 0)
    val profileCache = when (source["REDIS_PROFILE_CACHE"]) {
        null, "true" -> redis != null
        "false" -> false
        else -> throw InvalidSetting("REDIS_PROFILE_CACHE")
    }
    val profileInvalidationTopic = when (source["REDIS_PROFILE_INVALIDATION"]) {
        null, "false" -> null
        "true" -> {
            if (!profileCache || redis == null || postgres == null) throw InvalidSetting("REDIS_PROFILE_INVALIDATION")
            "profile.invalidate.${redis.namespace}.${redis.database}"
        }
        else -> throw InvalidSetting("REDIS_PROFILE_INVALIDATION")
    }
    val logCapacity = source.integer("LOG_CAPACITY", 1..65536, 256)
    // 当前 Native 自动调堆的目标利用率为 50%，回收触发点需给存活对象留出余量。
    val gcTriggerPercent = source.integer("GC_TRIGGER_PERCENT", 51..100, 60)
    val rustWorkers = source.integer("RUST_WORKERS", 1..4, 2)
    private val mode = source["AUTH"] ?: if (environment == "production") "accounts" else "demo"
    val accounts = mode == "accounts"

    val token = if (accounts) null else source.demoToken(server)

    init {
        if (poolReloadMillis > 0 && (database.driver == BackendDriver.MEMORY ||
                reloadIntervalMillis != 0 && reloadIntervalMillis != poolReloadMillis)
        ) throw InvalidSetting("POOL_RELOAD_INTERVAL_MS")
        if (reloadIntervalMillis > 0) {
            val endpoint = otlp?.endpoint ?: throw InvalidSetting("OTLP_ENDPOINT")
            val authority = endpoint.substringAfter("://").removeSuffix("/")
            val port = authority.substringAfter(':', "80")
            if (!validHost(authority.substringBefore(':')) || !port.matches(Regex("[0-9]{1,5}")) ||
                port.toInt() !in 1..65535) throw InvalidSetting("OTLP_ENDPOINT")
        }
        if (mode !in setOf("accounts", "demo")) throw InvalidSetting("AUTH")
        if (accounts && source["TOKEN"] != null) throw InvalidSetting("TOKEN")
        if ((accounts || redis != null) && database.driver == BackendDriver.MEMORY) throw InvalidSetting("POSTGRES")
    }

    /** 每次只替换一个资源，禁止半应用含多种变化的配置。 */
    fun reloadPool(next: Configuration): BackendConfig? {
        if (poolReloadMillis == 0) return null
        val allowed = setOf(
            "PG_POOL_SIZE", "PG_ACQUIRE_TIMEOUT_MS", "PG_IDLE_TIMEOUT_MS",
            "PG_MAX_LIFETIME_MS", "PG_TRANSACTION_TIMEOUT_MS",
        )
        val changed = (serverFields.values + backendFields.values).filter { source[it] != next[it] }
        if (changed.none { it in allowed } && reloadIntervalMillis > 0) return null
        if (next.environment != environment || changed.any { it !in allowed }) throw InvalidSetting("CONFIG_RESTART_REQUIRED")
        return BackendConfig(next, server)
    }

    /** 热更新仅接受 OTLP 目标变化，静态设置与环境必须和启动时一致。 */
    fun reloadedEndpoint(next: Configuration): String {
        if (next.environment != environment ||
            (serverFields.values + backendFields.values).any { it != "OTLP_ENDPOINT" && source[it] != next[it] }
        ) throw InvalidSetting("CONFIG_RESTART_REQUIRED")
        return BackendConfig(next, server).otlp?.endpoint ?: throw InvalidSetting("OTLP_ENDPOINT")
    }

    /** 只展示静态检查通过的非敏感字段，不连接数据库或加载驱动。 */
    fun summary(modules: List<String>): String = buildJsonObject {
        put("event", "config.valid")
        put("environment", environment)
        put("port", port)
        put("auth", mode)
        put("driver", database.driver.name.lowercase())
        put("postgres", postgres != null)
        put("redis", redis != null)
        put("files", fileDirectory != null)
        put("otlp", otlp != null)
        put("otlp_reload_interval_ms", reloadIntervalMillis)
        put("profile_cache", profileCache)
        put("profile_invalidation", profileInvalidationTopic != null)
        put("max_request_bytes", server.maxRequestBytes)
        put("max_requests", server.maxRequests)
        put("max_pending_requests", server.maxPendingRequests)
        put("max_subscriptions", server.maxSubscriptions)
        put("max_subscriptions_per_user", server.maxSubscriptionsPerUser)
        put("request_timeout_ms", server.requestTimeoutMillis)
        put("queue_timeout_ms", server.queueTimeoutMillis)
        put("pg_combine_profile_rename", database.combineProfileRename)
        put("pg_prepare_profile_transaction", database.prepareProfileTransaction)
        put("pg_reuse_profile_transaction", database.reuseProfileTransaction)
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
        put("gc_trigger_percent", gcTriggerPercent)
        put("rust_workers", rustWorkers)
        put("modules", JsonArray(modules.map { JsonPrimitive(it) }))
    }.toString()
}
