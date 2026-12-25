package @pkg@.server.bootstrap

import @pkg@.server.migration.generatedMigrations
import @pkg@.server.persistence.generatedSchema
import io.kotandem.config.database.DatabasePoolSettings
import io.kotandem.core.config.Configuration
import io.kotandem.data.mysql.connection.mysql
import io.kotandem.data.mysql.schema.MysqlMigrationAdapter
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.transaction.Database

/** 按脱敏配置打开 MySQL/MariaDB 连接池，未提供主机或库名时返回 null。 */
internal actual fun openConfiguredDatabase(configuration: Configuration): Database? {
    val host = configuration["PG_HOST"]?.takeIf { it.isNotBlank() } ?: return null
    val database = configuration["PG_DATABASE"]?.takeIf { it.isNotBlank() } ?: return null
    val username = configuration["PG_USERNAME"]?.takeIf { it.isNotBlank() } ?: return null
    val password = configuration["PG_PASSWORD"].orEmpty()
    val port = configuration.integer("PG_PORT", 1..65535, 3306)
    val pool = DatabasePoolSettings(configuration, 4)
    return mysql(
        host = host,
        database = database,
        username = username,
        password = password,
        port = port,
        capacity = pool.poolSize,
        acquireTimeoutMillis = pool.acquireTimeoutMillis,
        idleTimeoutMillis = pool.idleTimeoutMillis,
        maxLifetimeMillis = pool.maxLifetimeMillis,
        transactionTimeoutMillis = pool.transactionTimeoutMillis,
    )
}

/** 显式查看或执行内置 MySQL 迁移脚本；应用启动阶段不会自动运行迁移。 */
internal suspend fun runDatabaseMigrations(database: Database, apply: Boolean): MigrationStatus {
    val namespace = "kotandem"
    return if (apply) {
        MysqlMigrationAdapter.migrate(database, namespace, generatedMigrations, generatedSchema)
    } else {
        MysqlMigrationAdapter.status(database, namespace, generatedMigrations)
    }
}
