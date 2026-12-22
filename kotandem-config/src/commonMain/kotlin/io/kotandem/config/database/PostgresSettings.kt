package io.kotandem.config.database

import io.kotandem.config.source.validHost
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting

/** 仅在安装 PostgreSQL 的应用中启用数据源字段。 */
val postgresFields: Map<String, String> = mapOf(
    "datasource.default.driver" to "PG_DRIVER",
    "datasource.default.connection" to "POSTGRES",
    "datasource.default.host" to "PG_HOST",
    "datasource.default.port" to "PG_PORT",
    "datasource.default.database" to "PG_DATABASE",
    "datasource.default.username" to "PG_USERNAME",
    "datasource.default.password" to "PG_PASSWORD",
    "datasource.default.monitoring.enabled" to "PG_MONITORING_ENABLED",
    "datasource.default.monitoring.slowQueryMillis" to "PG_SLOW_QUERY_MS",
    "datasource.default.monitoring.logStatements" to "PG_LOG_STATEMENTS",
    "datasource.default.monitoring.traceTransactions" to "PG_TRACE_TRANSACTIONS",
    "datasource.default.transaction.timeoutMillis" to "PG_TRANSACTION_TIMEOUT_MS",
    "datasource.default.pool.maximumSize" to "PG_POOL_SIZE",
    "datasource.default.pool.acquireTimeoutMillis" to "PG_ACQUIRE_TIMEOUT_MS",
    "datasource.default.pool.idleTimeoutMillis" to "PG_IDLE_TIMEOUT_MS",
    "datasource.default.pool.maxLifetimeMillis" to "PG_MAX_LIFETIME_MS",
)

/**
 * Project Name: KoTandem
 * Class Name: PostgresSettings
 * Description: 校验默认连接池并将独立字段编码为 libpq 连接参数，保留旧版整串覆盖。
 */
class PostgresSettings(source: Configuration) {
    val poolSize: Int = source.integer("PG_POOL_SIZE", 1..256, 4)
    val acquireTimeoutMillis: Long = source.integer("PG_ACQUIRE_TIMEOUT_MS", 1..60_000, 5000).toLong()
    val idleTimeoutMillis: Long = source.integer("PG_IDLE_TIMEOUT_MS", 0..Int.MAX_VALUE, 600_000).toLong()
    val maxLifetimeMillis: Long = source.integer("PG_MAX_LIFETIME_MS", 0..Int.MAX_VALUE, 1_800_000).toLong()
    val transactionTimeoutMillis: Long = source.integer("PG_TRANSACTION_TIMEOUT_MS", 0..Int.MAX_VALUE, 0).toLong()
    val monitoringEnabled: Boolean = source.flag("PG_MONITORING_ENABLED", true)
    val slowQueryMillis: Long = source.integer("PG_SLOW_QUERY_MS", 0..Int.MAX_VALUE, 200).toLong()
    val logStatements: Boolean = source.flag("PG_LOG_STATEMENTS", false)
    val traceTransactions: Boolean = source.flag("PG_TRACE_TRANSACTIONS", false)
    val connection: String? = connectionInfo(source)

    private fun Configuration.flag(key: String, default: Boolean): Boolean = when (this[key]) {
        null -> default
        "true" -> true
        "false" -> false
        else -> throw InvalidSetting(key)
    }

    private fun connectionInfo(source: Configuration): String? {
        val driver = source["PG_DRIVER"]
        if (driver != null && driver != "postgresql") throw InvalidSetting("PG_DRIVER")
        source["POSTGRES"]?.let {
            if (it.isBlank() || '\u0000' in it) throw InvalidSetting("POSTGRES")
            return it
        }
        val host = source["PG_HOST"]
        if (driver == null && host == null && listOf("PG_PORT", "PG_DATABASE", "PG_USERNAME", "PG_PASSWORD").all { source[it] == null }) {
            return null
        }
        if (host == null || !(validHost(host) || host.startsWith('/'))) throw InvalidSetting("PG_HOST")
        val port = source.integer("PG_PORT", 1..65535, 5432)
        fun quote(key: String, value: String?): String {
            if (value.isNullOrBlank() || '\u0000' in value) throw InvalidSetting(key)
            return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"
        }
        val database = quote("PG_DATABASE", source["PG_DATABASE"])
        val user = quote("PG_USERNAME", source["PG_USERNAME"])
        val password = source["PG_PASSWORD"]?.let { " password=" + quote("PG_PASSWORD", it) }.orEmpty()
        return "host=${quote("PG_HOST", host)} port=$port dbname=$database user=$user$password"
    }
}
