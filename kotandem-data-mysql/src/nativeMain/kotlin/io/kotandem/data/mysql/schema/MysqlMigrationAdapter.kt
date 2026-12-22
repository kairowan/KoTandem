package io.kotandem.data.mysql.schema

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationAdapter
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.transaction.Database

/**
 * Project Name: KoTandem
 * Class Name: MysqlMigrationAdapter
 * Description: 将 MySQL 的命名锁迁移实现接入统一的迁移适配器入口。
 */
object MysqlMigrationAdapter : MigrationAdapter {
    override val dialect: SqlDialect = MySqlDialect

    override suspend fun status(database: Database, namespace: String, scripts: List<Migration>): MigrationStatus =
        database.mysqlMigrationStatus(namespace, scripts)

    override suspend fun migrate(
        database: Database,
        namespace: String,
        scripts: List<Migration>,
        tables: List<TableSchema>,
    ): MigrationStatus = database.migrateMysql(namespace, scripts, tables)
}
