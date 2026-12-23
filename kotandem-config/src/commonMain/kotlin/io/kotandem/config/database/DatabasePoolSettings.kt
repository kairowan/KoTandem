package io.kotandem.config.database

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting

/**
 * Project Name: KoTandem
 * Class Name: DatabasePoolSettings
 * Description: 复用默认数据源的池容量、超时与监控校验，延续已有 PG 环境变量名。
 */
open class DatabasePoolSettings(source: Configuration, defaultCapacity: Int = 4) {
    val poolSize: Int = source.integer("PG_POOL_SIZE", 1..256, defaultCapacity)
    val acquireTimeoutMillis: Long = source.integer("PG_ACQUIRE_TIMEOUT_MS", 1..60_000, 5000).toLong()
    val idleTimeoutMillis: Long = source.integer("PG_IDLE_TIMEOUT_MS", 0..Int.MAX_VALUE, 600_000).toLong()
    val maxLifetimeMillis: Long = source.integer("PG_MAX_LIFETIME_MS", 0..Int.MAX_VALUE, 1_800_000).toLong()
    val transactionTimeoutMillis: Long = source.integer("PG_TRANSACTION_TIMEOUT_MS", 0..Int.MAX_VALUE, 0).toLong()
    val monitoringEnabled: Boolean = source.flag("PG_MONITORING_ENABLED", true)
    val slowQueryMillis: Long = source.integer("PG_SLOW_QUERY_MS", 0..Int.MAX_VALUE, 200).toLong()
    val logStatements: Boolean = source.flag("PG_LOG_STATEMENTS", false)
    val traceTransactions: Boolean = source.flag("PG_TRACE_TRANSACTIONS", false)

    private fun Configuration.flag(key: String, default: Boolean): Boolean = when (this[key]) {
        null -> default
        "true" -> true
        "false" -> false
        else -> throw InvalidSetting(key)
    }
}
