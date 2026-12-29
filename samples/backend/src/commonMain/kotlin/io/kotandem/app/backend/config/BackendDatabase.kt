package io.kotandem.app.backend.config

import io.kotandem.config.database.DatabasePoolSettings
import io.kotandem.config.database.PostgresSettings
import io.kotandem.config.source.validHost
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting

/** 示例后端支持的持久化驱动，未配置数据源时使用内存。 */
internal enum class BackendDriver { POSTGRESQL, MYSQL, SQLITE, MEMORY }

/** 服务启动与迁移命令共享的离线校验，驱动和连接字段必须匹配。 */
internal class BackendDatabase(source: Configuration) {
    val pool: DatabasePoolSettings
    val driver: BackendDriver
    val postgres: String?
    val database: String
    val host: String
    val port: Int
    val username: String
    val password: String

    init {
        fun required(key: String): String = source[key]?.takeIf { it.isNotBlank() && '\u0000' !in it }
            ?: throw InvalidSetting(key)
        val selected = source["PG_DRIVER"]
        if (selected == "sqlite" || selected == "mysql") {
            if (source["POSTGRES"] != null) throw InvalidSetting("POSTGRES")
            postgres = null
            database = required("PG_DATABASE")
            if (selected == "sqlite") {
                driver = BackendDriver.SQLITE
                if (database == ":memory:" || database.startsWith("file:")) throw InvalidSetting("PG_DATABASE")
                for (key in listOf("PG_HOST", "PG_PORT", "PG_USERNAME", "PG_PASSWORD")) {
                    if (source[key] != null) throw InvalidSetting(key)
                }
            } else {
                driver = BackendDriver.MYSQL
                if (!database.matches(Regex("[a-z][a-z0-9_]{0,62}"))) throw InvalidSetting("PG_DATABASE")
            }
            pool = DatabasePoolSettings(source, if (driver == BackendDriver.SQLITE) 1 else 4)
        } else {
            val settings = PostgresSettings(source)
            postgres = settings.connection
            pool = settings
            driver = if (postgres == null) BackendDriver.MEMORY else BackendDriver.POSTGRESQL
            database = "kotandem"
        }
        host = if (driver == BackendDriver.MYSQL) required("PG_HOST") else ""
        if (driver == BackendDriver.MYSQL && !validHost(host)) throw InvalidSetting("PG_HOST")
        port = if (driver == BackendDriver.MYSQL) source.integer("PG_PORT", 1..65535, 3306) else 0
        username = if (driver == BackendDriver.MYSQL) required("PG_USERNAME") else ""
        password = if (driver == BackendDriver.MYSQL && source["PG_PASSWORD"] != null) required("PG_PASSWORD") else ""
    }

    val reuseProfileTransaction = when (source["PG_REUSE_PROFILE_TRANSACTION"]) {
        null, "false" -> false
        "true" -> {
            if (driver != BackendDriver.POSTGRESQL) throw InvalidSetting("PG_REUSE_PROFILE_TRANSACTION")
            true
        }
        else -> throw InvalidSetting("PG_REUSE_PROFILE_TRANSACTION")
    }

    val combineProfileRename = when (source["PG_COMBINE_PROFILE_RENAME"]) {
        null, "false" -> false
        "true" -> {
            if (source.environment != "test" || !reuseProfileTransaction) throw InvalidSetting("PG_COMBINE_PROFILE_RENAME")
            true
        }
        else -> throw InvalidSetting("PG_COMBINE_PROFILE_RENAME")
    }

    val prepareProfileTransaction = when (source["PG_PREPARE_PROFILE_TRANSACTION"]) {
        null, "false" -> false
        "true" -> {
            if (!reuseProfileTransaction) throw InvalidSetting("PG_PREPARE_PROFILE_TRANSACTION")
            true
        }
        else -> throw InvalidSetting("PG_PREPARE_PROFILE_TRANSACTION")
    }

    val namespace: String get() = if (driver == BackendDriver.SQLITE) "main" else database
}
