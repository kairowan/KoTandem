package io.kotandem.data.postgres.schema

import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationAdapter
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.transaction.Database

/**
 * Project Name: KoTandem
 * Class Name: PostgresMigrationAdapter
 * Description: 将 PostgreSQL 的咨询锁迁移实现接入统一的迁移适配器入口。
 */
object PostgresMigrationAdapter : MigrationAdapter {
    override val dialect: SqlDialect = PostgresDialect

    override suspend fun status(database: Database, namespace: String, scripts: List<Migration>): MigrationStatus =
        database.migrationStatus(namespace, scripts)

    override suspend fun migrate(
        database: Database,
        namespace: String,
        scripts: List<Migration>,
        tables: List<TableSchema>,
    ): MigrationStatus = database.migrate(namespace, scripts, tables)
}
