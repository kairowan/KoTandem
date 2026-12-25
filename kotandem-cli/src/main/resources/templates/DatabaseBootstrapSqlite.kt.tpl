package @pkg@.server.bootstrap

import @pkg@.server.migration.generatedMigrations
import @pkg@.server.persistence.generatedSchema
import io.kotandem.core.config.Configuration
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.sqlite.connection.sqlite
import io.kotandem.data.sqlite.schema.SqliteMigrationAdapter
import io.kotandem.data.transaction.Database

/** 按配置打开 SQLite 连接池；默认容量为 1 且开启外键检查，调用方负责关闭。 */
internal actual fun openConfiguredDatabase(configuration: Configuration): Database {
    val path = configuration["PG_DATABASE"]?.takeIf { it.isNotBlank() } ?: "build/data/app.db"
    return sqlite(path = path, capacity = 1, foreignKeys = true)
}

/** 显式查看或执行内置 SQLite 迁移脚本；应用启动阶段不会自动运行迁移。 */
internal suspend fun runDatabaseMigrations(database: Database, apply: Boolean): MigrationStatus =
    if (apply) {
        SqliteMigrationAdapter.migrate(database, "main", generatedMigrations, generatedSchema)
    } else {
        SqliteMigrationAdapter.status(database, "main", generatedMigrations)
    }
