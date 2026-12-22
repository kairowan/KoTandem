package io.kotandem.data.schema

import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.transaction.Database

/**
 * Project Name: KoTandem
 * Class Name: MigrationAdapter
 * Description: 通过同一组入口在具体数据库上读取和执行版本迁移。
 */
interface MigrationAdapter {
    /** 当前适配器对应的数据库方言。 */
    val dialect: SqlDialect

    /** 只读检查迁移历史、待执行数量和记录冲突。 */
    suspend fun status(database: Database, namespace: String, scripts: List<Migration>): MigrationStatus

    /** 获取该方言的迁移锁，应用待执行脚本并校验实体结构。 */
    suspend fun migrate(
        database: Database,
        namespace: String,
        scripts: List<Migration>,
        tables: List<TableSchema>,
    ): MigrationStatus
}
