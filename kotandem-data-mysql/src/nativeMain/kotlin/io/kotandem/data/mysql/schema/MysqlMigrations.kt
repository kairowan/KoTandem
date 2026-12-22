package io.kotandem.data.mysql.schema

import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SqlSession

private const val HISTORY = "kotandem_migrations"
private val DATABASE = Regex("[a-z][a-z0-9_]{0,62}")

/** 在 MySQL 事务内读取迁移历史；存在待执行或历史冲突时由迁移命令报告，不修改数据库。 */
suspend fun Database.mysqlMigrationStatus(database: String, scripts: List<Migration>): MigrationStatus =
    transaction(isolation = Isolation.READ_COMMITTED) {
        val lock = mysqlMigrationLock(database, scripts)
        try {
            val recorded = mysqlCheckHistory(database, scripts)
            MigrationStatus(scripts.getOrNull(recorded - 1)?.version ?: 0, 0, scripts.size - recorded)
        } finally {
            fetch("SELECT RELEASE_LOCK(\$1) AS released", SqlParameter.text(lock)).values
        }
    }

/**
 * 用命名锁串行执行 MySQL 迁移并校验实体结构。MySQL DDL 会隐式提交，不能像 PostgreSQL 那样
 * 与迁移历史共用一个可回滚事务；失败后未记录的版本可在修复脚本后重试，脚本必须保持幂等。
 */
suspend fun Database.migrateMysql(
    database: String,
    scripts: List<Migration>,
    tables: List<TableSchema>,
): MigrationStatus = transaction(isolation = Isolation.READ_COMMITTED) {
    val lock = mysqlMigrationLock(database, scripts)
    try {
        val recorded = mysqlCheckHistory(database, scripts)
        if (recorded == 0) {
            query(
                "CREATE TABLE IF NOT EXISTS `$database`.`$HISTORY` (" +
                    "version INT NOT NULL PRIMARY KEY, name VARCHAR(255) NOT NULL, " +
                    "checksum CHAR(64) NOT NULL, applied_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)" +
                    ") ENGINE=InnoDB",
            )
        }
        for (script in scripts.drop(recorded)) {
            for (statement in script.statements) query(statement)
            query(
                "INSERT INTO `$database`.`$HISTORY` (version, name, checksum) VALUES ($1, $2, $3)",
                script.version.toString(),
                script.name,
                script.checksum,
            )
        }
        validateMysqlSchema(tables)
        MigrationStatus(scripts.last().version, scripts.size - recorded, 0)
    } finally {
        fetch("SELECT RELEASE_LOCK(\$1) AS released", SqlParameter.text(lock)).values
    }
}

private suspend fun SqlSession.mysqlMigrationLock(database: String, scripts: List<Migration>): String {
    require(database.matches(DATABASE)) { "Invalid MySQL migration database" }
    require(scripts.isNotEmpty() && scripts.zipWithNext().all { (a, b) -> a.version < b.version }) {
        "Invalid MySQL migration script order"
    }
    val lock = "kotandem_migrate_${database.take(44)}"
    val acquired = fetch("SELECT GET_LOCK(\$1, 30) AS acquired", SqlParameter.text(lock)).one { int("acquired") }
    if (acquired != 1) throw MigrationConflict("lock")
    return lock
}

private suspend fun SqlSession.mysqlCheckHistory(database: String, scripts: List<Migration>): Int {
    val exists = fetch(
        "SELECT COUNT(*) AS count FROM information_schema.tables " +
            "WHERE table_schema = \$1 AND table_name = \$2",
        SqlParameter.text(database),
        SqlParameter.text(HISTORY),
    ).one { long("count") }
    if (exists == 0L) return 0
    val rows = fetch(
        "SELECT version, name, checksum FROM `$database`.`$HISTORY` ORDER BY version LIMIT \$1",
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
