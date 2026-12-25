package @pkg@.server.bootstrap

import @pkg@.server.migration.generatedMigrations
import @pkg@.server.persistence.generatedSchema
import io.kotandem.config.database.PostgresSettings
import io.kotandem.core.config.Configuration
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.postgres.schema.PostgresMigrationAdapter
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.transaction.Database

/** 按脱敏配置打开 PostgreSQL 连接池，未提供连接设置时返回 null。 */
internal actual fun openConfiguredDatabase(configuration: Configuration): Database? {
    val settings = PostgresSettings(configuration)
    val connection = settings.connection ?: return null
    return postgres(
        connectionInfo = connection,
        capacity = settings.poolSize,
        acquireTimeoutMillis = settings.acquireTimeoutMillis,
        idleTimeoutMillis = settings.idleTimeoutMillis,
        maxLifetimeMillis = settings.maxLifetimeMillis,
        transactionTimeoutMillis = settings.transactionTimeoutMillis,
    )
}

/** 显式查看或执行内置 PostgreSQL 迁移脚本；应用启动阶段不会自动运行迁移。 */
internal suspend fun runDatabaseMigrations(database: Database, apply: Boolean): MigrationStatus =
    if (apply) {
        PostgresMigrationAdapter.migrate(database, "kotandem", generatedMigrations, generatedSchema)
    } else {
        PostgresMigrationAdapter.status(database, "kotandem", generatedMigrations)
    }
