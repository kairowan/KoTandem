package io.kotandem.data.postgres.schema

import io.kotandem.data.schema.SchemaColumnSnapshot
import io.kotandem.data.schema.SchemaTableSnapshot
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.SqlSession

private val QUALIFIED_TABLE = Regex("[a-z][a-z0-9_]{0,62}\\.[a-z][a-z0-9_]{0,62}")
private val SCHEMA_NAME = Regex("[a-z][a-z0-9_]{0,62}")

private const val TABLES = """
    SELECT c.relname AS name
    FROM pg_catalog.pg_class c
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = $1 AND c.relkind IN ('r', 'p')
    ORDER BY c.relname
"""

/**
 * 读取列出的限定表名对应的系统目录结构快照，供 [io.kotandem.data.schema.SchemaDiff] 离线比较。
 *
 * 只返回存在的表；缺失的表不进入结果，由差异计算报告。读取系统目录的表结构，不读取任何数据行，
 * 也不执行传入的 SQL。表名使用与 [io.kotandem.data.schema.TableSchema] 相同的小写限定名格式。
 */
suspend fun SqlSession.schemaSnapshot(tables: List<String>): List<SchemaTableSnapshot> {
    val result = mutableListOf<SchemaTableSnapshot>()
    for (table in tables) {
        require(table.matches(QUALIFIED_TABLE)) { "Invalid schema snapshot table" }
        val (schema, name) = table.split('.')
        readSnapshot(schema, name)?.let(result::add)
    }
    return result
}

/**
 * 枚举指定 schema 内的普通表和分区表并读取结构快照，按表名排序。
 *
 * 与按表名读取的入口一样只访问 PostgreSQL 系统目录；用于发现实体清单之外的表，不读取列值。
 */
suspend fun SqlSession.schemaSnapshot(schema: String): List<SchemaTableSnapshot> {
    require(schema.matches(SCHEMA_NAME)) { "Invalid schema snapshot schema" }
    val names = fetch(TABLES, SqlParameter.text(schema)).many { text("name") }
    val result = mutableListOf<SchemaTableSnapshot>()
    for (name in names) readSnapshot(schema, name)?.let(result::add)
    return result
}

private suspend fun SqlSession.readSnapshot(schema: String, name: String): SchemaTableSnapshot? {
    val columns = actualColumns(schema, name)
    if (columns.isEmpty()) return null
    return SchemaTableSnapshot(
        "$schema.$name",
        columns.map { (columnName, column) ->
            SchemaColumnSnapshot(
                name = columnName,
                type = scalarTypeOf(column.type),
                databaseType = column.databaseType,
                nullable = column.nullable,
                primaryKey = column.primaryKey,
                generated = column.generated,
            )
        },
    )
}
