package io.kotandem.data.sqlite.schema

import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationAdapter
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession

private const val SQLITE_HISTORY = "kotandem_migrations"

/** 在 SQLite 的写事务中读取迁移历史与待执行数量，不修改数据库。 */
suspend fun Database.sqliteMigrationStatus(scripts: List<Migration>): MigrationStatus = transaction {
    val recorded = sqliteCheckHistory(scripts)
    MigrationStatus(scripts.getOrNull(recorded - 1)?.version ?: 0, 0, scripts.size - recorded)
}

/**
 * 通过 SQLite 的 IMMEDIATE 写事务串行执行迁移，并校验实体结构。SQLite 的 DDL 可随事务回滚，
 * 因此脚本、历史记录与结构校验要么一起提交，要么一起回滚。
 */
suspend fun Database.migrateSqlite(scripts: List<Migration>, tables: List<TableSchema>): MigrationStatus =
    transaction {
        val recorded = sqliteCheckHistory(scripts)
        if (recorded == 0) {
            query(
                "CREATE TABLE IF NOT EXISTS \"$SQLITE_HISTORY\" (" +
                    "version INTEGER NOT NULL PRIMARY KEY, name TEXT NOT NULL, checksum TEXT NOT NULL, " +
                    "applied_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s', 'now') AS INTEGER) * 1000)" +
                    ")",
            )
        }
        for (script in scripts.drop(recorded)) {
            for (statement in script.statements) query(statement)
            fetch(
                "INSERT INTO \"$SQLITE_HISTORY\" (version, name, checksum) VALUES (\$1, \$2, \$3)",
                SqlParameter.int(script.version),
                SqlParameter.text(script.name),
                SqlParameter.text(script.checksum),
            )
        }
        validateSqliteSchema(tables)
        MigrationStatus(scripts.last().version, scripts.size - recorded, 0)
    }

private suspend fun SqlSession.sqliteCheckHistory(scripts: List<Migration>): Int {
    require(scripts.isNotEmpty() && scripts.zipWithNext().all { (a, b) -> a.version < b.version }) {
        "Invalid SQLite migration script order"
    }
    val exists = fetch(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name = \$1",
        SqlParameter.text(SQLITE_HISTORY),
    ).values.isNotEmpty()
    if (!exists) return 0
    val rows = fetch(
        "SELECT version, name, checksum FROM \"$SQLITE_HISTORY\" ORDER BY version LIMIT \$1",
        SqlParameter.int(scripts.size + 1),
    ).values
    if (rows.isEmpty() || rows.size > scripts.size) throw MigrationConflict("history")
    for ((index, row) in rows.withIndex()) {
        val script = scripts[index]
        if (row[0] != script.version.toString() || row[1] != script.name || row[2] != script.checksum) {
            throw MigrationConflict("history")
        }
    }
    return rows.size
}

/**
 * Project Name: KoTandem
 * Class Name: SqliteMigrationAdapter
 * Description: 把 SQLite 的 IMMEDIATE 事务迁移接入统一的迁移适配器入口。
 */
object SqliteMigrationAdapter : MigrationAdapter {
    override val dialect: SqlDialect = SqliteDialect

    /** SQLite 连接只有一个 main 数据库；namespace 仅用于沿用统一入口。 */
    override suspend fun status(database: Database, namespace: String, scripts: List<Migration>): MigrationStatus =
        database.sqliteMigrationStatus(scripts)

    override suspend fun migrate(
        database: Database,
        namespace: String,
        scripts: List<Migration>,
        tables: List<TableSchema>,
    ): MigrationStatus = database.migrateSqlite(scripts, tables)
}
