package io.kotandem.data.sqlite.schema

import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.SchemaColumnSnapshot
import io.kotandem.data.schema.SchemaTableSnapshot
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.SqlSession

/** 报告 SQLite 目录结构与实体声明首次不兼容的字段。 */
class SqliteSchemaMismatch internal constructor(val field: String, val reason: String) :
    IllegalStateException("Schema mismatch: $field ($reason)")

/** 从 SQLite table_xinfo 复制的列属性。 */
internal class SqliteActualColumn(
    val type: String,
    val nullable: Boolean,
    val primaryKey: Boolean,
    val generated: Boolean,
)

private val QUALIFIED_TABLE = Regex("[a-z][a-z0-9_]{0,62}\\.[a-z][a-z0-9_]{0,62}")
private val SCHEMA_NAME = Regex("[a-z][a-z0-9_]{0,62}")
private val TABLE_NAME = Regex("[a-z][a-z0-9_]{0,62}")

/** 只读检查主键、列类型、空值约束和可写性，允许额外列以兼容增量迁移。 */
suspend fun SqlSession.validateSqliteSchema(tables: List<TableSchema>) {
    for (table in tables) {
        val (_, name) = table.table.split('.')
        val columns = actualSqliteColumns(name)
        if (columns.isEmpty()) throw SqliteSchemaMismatch(table.table, "table")
        if (columns.values.count { it.primaryKey } != 1) {
            throw SqliteSchemaMismatch(table.table, "primary_key")
        }
        for (column in table.columns) {
            val field = "${table.table}.${column.name}"
            val actual = columns[column.name] ?: throw SqliteSchemaMismatch(field, "column")
            if (column.name == table.key && !actual.primaryKey) throw SqliteSchemaMismatch(field, "primary_key")
            if (sqliteScalarTypeOf(actual.type) != column.type) throw SqliteSchemaMismatch(field, "type")
            if (column.nullable != actual.nullable) throw SqliteSchemaMismatch(field, "nullability")
            if (column.writable && actual.generated) throw SqliteSchemaMismatch(field, "generated")
        }
    }
}

/** 读取一张表当前的全部列；表不存在时返回空映射。 */
internal suspend fun SqlSession.actualSqliteColumns(name: String): Map<String, SqliteActualColumn> {
    require(TABLE_NAME.matches(name)) { "Invalid SQLite table name" }
    return fetch("PRAGMA table_xinfo(\"$name\")").many {
        text("name") to SqliteActualColumn(
            type = text("type"),
            nullable = int("notnull") == 0 && int("pk") == 0,
            primaryKey = int("pk") != 0,
            generated = int("hidden") == 2 || int("hidden") == 3,
        )
    }.toMap()
}

/** 把 SQLite 声明类型归一为实体标量类型；未知类型返回 null。 */
internal fun sqliteScalarTypeOf(declared: String): ScalarType? =
    when (declared.substringBefore('(').trim().uppercase()) {
        "TEXT", "VARCHAR", "CHAR", "CLOB", "NVARCHAR", "NCHAR" -> ScalarType.STRING
        "INT", "INTEGER", "SMALLINT", "MEDIUMINT" -> ScalarType.INT
        "BIGINT" -> ScalarType.LONG
        "BOOLEAN", "BOOL" -> ScalarType.BOOLEAN
        else -> null
    }

/** 读取列出的限定表名对应的目录结构快照；缺失的表不进入结果。 */
suspend fun SqlSession.sqliteSchemaSnapshot(tables: List<String>): List<SchemaTableSnapshot> {
    val result = mutableListOf<SchemaTableSnapshot>()
    for (table in tables) {
        require(table.matches(QUALIFIED_TABLE)) { "Invalid SQLite schema snapshot table" }
        val (schema, name) = table.split('.')
        readSqliteSnapshot(schema, name)?.let(result::add)
    }
    return result
}

/** 枚举当前 SQLite 数据库的全部用户表并读取结构快照，按表名排序。 */
suspend fun SqlSession.sqliteSchemaSnapshot(schema: String): List<SchemaTableSnapshot> {
    require(SCHEMA_NAME.matches(schema)) { "Invalid SQLite schema snapshot schema" }
    val names = fetch(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
    ).many { text("name") }
    val result = mutableListOf<SchemaTableSnapshot>()
    for (name in names) readSqliteSnapshot(schema, name)?.let(result::add)
    return result
}

private suspend fun SqlSession.readSqliteSnapshot(schema: String, name: String): SchemaTableSnapshot? {
    val columns = actualSqliteColumns(name)
    if (columns.isEmpty()) return null
    return SchemaTableSnapshot(
        "$schema.$name",
        columns.map { (columnName, column) ->
            SchemaColumnSnapshot(
                name = columnName,
                type = sqliteScalarTypeOf(column.type),
                databaseType = column.type.ifBlank { "BLOB" },
                nullable = column.nullable,
                primaryKey = column.primaryKey,
                generated = column.generated,
            )
        },
    )
}
