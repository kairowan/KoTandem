package io.kotandem.data.mysql.schema

import io.kotandem.data.schema.ColumnSchema
import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.SchemaColumnSnapshot
import io.kotandem.data.schema.SchemaTableSnapshot
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.SqlSession

/** 报告 MySQL 目录结构与实体声明首次不兼容的字段。 */
class MysqlSchemaMismatch internal constructor(val field: String, val reason: String) :
    IllegalStateException("Schema mismatch: $field ($reason)")

/** 从 MySQL information_schema 复制的列属性。 */
internal class MysqlActualColumn(
    val type: String,
    val databaseType: String,
    val nullable: Boolean,
    val primaryKey: Boolean,
    val generated: Boolean,
)

private const val COLUMNS = """
    SELECT COLUMN_NAME AS name, DATA_TYPE AS type, COLUMN_TYPE AS database_type,
           (IS_NULLABLE = 'YES') AS nullable, (COLUMN_KEY = 'PRI') AS primary_key,
           (EXTRA LIKE '%VIRTUAL GENERATED%' OR EXTRA LIKE '%STORED GENERATED%'
            OR EXTRA LIKE '%auto_increment%') AS `generated`
    FROM information_schema.columns
    WHERE table_schema = ${'$'}1 AND table_name = ${'$'}2
    ORDER BY ORDINAL_POSITION
"""

private const val TABLES = """
    SELECT TABLE_NAME AS name FROM information_schema.tables
    WHERE table_schema = ${'$'}1 AND table_type = 'BASE TABLE' ORDER BY TABLE_NAME
"""

/** 只读检查主键、列类型、空值约束和可写性，允许额外列以兼容增量迁移。 */
suspend fun SqlSession.validateMysqlSchema(tables: List<TableSchema>) {
    for (table in tables) {
        val (schema, name) = table.table.split('.')
        val columns = actualMysqlColumns(schema, name)
        if (columns.isEmpty()) throw MysqlSchemaMismatch(table.table, "table")
        if (columns.values.count { it.primaryKey } != 1) {
            throw MysqlSchemaMismatch(table.table, "primary_key")
        }
        for (column in table.columns) {
            val field = "${table.table}.${column.name}"
            val actual = columns[column.name] ?: throw MysqlSchemaMismatch(field, "column")
            if (column.name == table.key && !actual.primaryKey) throw MysqlSchemaMismatch(field, "primary_key")
            if (mysqlScalarTypeOf(actual.type, actual.databaseType) != column.type) {
                throw MysqlSchemaMismatch(field, "type")
            }
            if (column.nullable != actual.nullable) throw MysqlSchemaMismatch(field, "nullability")
            if (column.writable && actual.generated) throw MysqlSchemaMismatch(field, "generated")
        }
    }
}

/** 读取一张表当前的全部列；表不存在或没有可见列时返回空映射。 */
internal suspend fun SqlSession.actualMysqlColumns(schema: String, name: String): Map<String, MysqlActualColumn> =
    fetch(COLUMNS, SqlParameter.text(schema), SqlParameter.text(name)).many {
        text("name") to MysqlActualColumn(
            type = text("type"),
            databaseType = text("database_type"),
            nullable = boolean("nullable"),
            primaryKey = boolean("primary_key"),
            generated = boolean("generated"),
        )
    }.toMap()

/** 把 MySQL data_type/column_type 归一为实体标量类型；未知类型返回 null。 */
internal fun mysqlScalarTypeOf(dataType: String, columnType: String): ScalarType? = when (dataType.lowercase()) {
    "char", "varchar", "tinytext", "text", "mediumtext", "longtext" -> ScalarType.STRING
    "tinyint" -> if (columnType.startsWith("tinyint(1)")) ScalarType.BOOLEAN else null
    "boolean" -> ScalarType.BOOLEAN
    "int", "integer" -> ScalarType.INT
    "bigint" -> ScalarType.LONG
    else -> null
}

/** 读取列出的限定表名对应的目录结构快照；缺失的表不进入结果。 */
suspend fun SqlSession.mysqlSchemaSnapshot(tables: List<String>): List<SchemaTableSnapshot> {
    val result = mutableListOf<SchemaTableSnapshot>()
    for (table in tables) {
        val (schema, name) = table.split('.')
        readMysqlSnapshot(schema, name)?.let(result::add)
    }
    return result
}

/** 枚举指定 MySQL schema 的全部普通表并读取结构快照，按表名排序。 */
suspend fun SqlSession.mysqlSchemaSnapshot(schema: String): List<SchemaTableSnapshot> {
    val names = fetch(TABLES, SqlParameter.text(schema)).many { text("name") }
    val result = mutableListOf<SchemaTableSnapshot>()
    for (name in names) readMysqlSnapshot(schema, name)?.let(result::add)
    return result
}

private suspend fun SqlSession.readMysqlSnapshot(schema: String, name: String): SchemaTableSnapshot? {
    val columns = actualMysqlColumns(schema, name)
    if (columns.isEmpty()) return null
    return SchemaTableSnapshot(
        "$schema.$name",
        columns.map { (columnName, column) ->
            SchemaColumnSnapshot(
                name = columnName,
                type = mysqlScalarTypeOf(column.type, column.databaseType),
                databaseType = column.databaseType,
                nullable = column.nullable,
                primaryKey = column.primaryKey,
                generated = column.generated,
            )
        },
    )
}
