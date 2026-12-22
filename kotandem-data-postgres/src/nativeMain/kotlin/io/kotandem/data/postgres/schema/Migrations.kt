package io.kotandem.data.postgres.schema

import io.kotandem.data.schema.Migration
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession

/** 在只读事务中核对迁移顺序和摘要，空库不会产生历史表。 */
suspend fun Database.migrationStatus(schema: String, scripts: List<Migration>): MigrationStatus = transaction {
    query("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY")
    val recorded = checkHistory(schema, scripts)
    MigrationStatus(scripts.getOrNull(recorded - 1)?.version ?: 0, 0, scripts.size - recorded)
}

/** 按版本应用受信任的构建期脚本。结构校验、脚本与历史写入在同一事务内提交或回滚。 */
suspend fun Database.migrate(
    schema: String,
    scripts: List<Migration>,
    tables: List<TableSchema>,
): MigrationStatus = transaction {
    query("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
    val recorded = checkHistory(schema, scripts)
    val history = "\"$schema\".kotandem_migrations"
    if (recorded == 0) {
        query("CREATE SCHEMA \"$schema\"")
        query(
            """CREATE TABLE $history (
                version integer PRIMARY KEY, name text NOT NULL, checksum text NOT NULL,
                applied_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
            )"""
        )
    }
    for (script in scripts.drop(recorded)) {
        for (statement in script.statements) query(statement)
        query("INSERT INTO $history (version, name, checksum) VALUES ($1, $2, $3)",
            script.version.toString(), script.name, script.checksum)
    }
    validateSchema(tables)
    MigrationStatus(scripts.last().version, scripts.size - recorded, 0)
}

private suspend fun SqlSession.checkHistory(schema: String, scripts: List<Migration>): Int {
    require(schema.matches(Regex("[a-z][a-z0-9_]{0,62}")))
    require(scripts.isNotEmpty() && scripts.zipWithNext().all { (a, b) -> a.version < b.version })
    // 先取得事务锁，再用新的 READ COMMITTED 快照读取先行实例已经提交的历史。
    query("SELECT pg_catalog.pg_advisory_xact_lock(hashtext(current_database()), hashtext($1))", schema)
    val exists = query(
        """SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = $1),
                  EXISTS (SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                          WHERE n.nspname = $1 AND c.relname = 'kotandem_migrations' AND c.relkind = 'r')""", schema
    ).single()
    if (exists.first() == "f") return 0
    if (exists.last() != "t") throw MigrationConflict("unmanaged")
    val rows = query(
        "SELECT version, name, checksum FROM \"$schema\".kotandem_migrations ORDER BY version LIMIT $1",
        (scripts.size + 1).toString(),
    )
    if (rows.isEmpty() || rows.size > scripts.size) throw MigrationConflict("history")
    for ((index, row) in rows.withIndex()) {
        val script = scripts[index]
        if (row[0] != script.version.toString() || row[1] != script.name || row[2] != script.checksum) {
            throw MigrationConflict("history")
        }
    }
    return rows.size
}
