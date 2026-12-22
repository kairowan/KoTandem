package io.kotandem.data.postgres.schema

import io.kotandem.data.schema.ScalarType
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.SqlSession

/** 报告首次不兼容的实体声明。诊断仅引用已校验的映射名，不包含驱动消息或数据行。 */
class SchemaMismatch internal constructor(val field: String, val reason: String) :
    IllegalStateException("Schema mismatch: $field ($reason)")

/** 保存从 PostgreSQL 系统目录复制的列属性。 */
internal class ActualColumn(
    val type: String,
    val databaseType: String,
    val nullable: Boolean,
    val primaryKey: Boolean,
    val generated: Boolean,
)

private const val COLUMNS = """
    SELECT a.attname AS name,
           CASE WHEN t.typnamespace = 'pg_catalog'::regnamespace THEN t.typname ELSE '' END AS type,
           pg_catalog.format_type(a.atttypid, a.atttypmod) AS database_type,
           NOT a.attnotnull AS nullable,
           EXISTS (
               SELECT 1 FROM pg_catalog.pg_index i
               WHERE i.indrelid = c.oid AND i.indisprimary AND i.indisvalid
                 AND i.indnkeyatts = 1 AND i.indkey[0] = a.attnum
           ) AS primary_key,
           (a.attgenerated <> '' OR a.attidentity = 'a') AS generated
    FROM pg_catalog.pg_class c
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE n.nspname = $1 AND c.relname = $2 AND c.relkind IN ('r', 'p')
      AND a.attnum > 0 AND NOT a.attisdropped
    ORDER BY a.attnum
"""

/** 只读检查主键、列类型、空值约束和可写性，允许额外列以兼容增量迁移。 */
suspend fun SqlSession.validateSchema(tables: List<TableSchema>) {
    for (table in tables) {
        val (schema, name) = table.table.split('.')
        val columns = actualColumns(schema, name)
        if (columns.isEmpty()) throw SchemaMismatch(table.table, "table")
        for (column in table.columns) {
            val field = "${table.table}.${column.name}"
            val actual = columns[column.name] ?: throw SchemaMismatch(field, "column")
            if (column.name == table.key && !actual.primaryKey) throw SchemaMismatch(field, "primary_key")
            if (scalarTypeOf(actual.type) != column.type) throw SchemaMismatch(field, "type")
            if (column.nullable != actual.nullable) throw SchemaMismatch(field, "nullability")
            if (column.writable && actual.generated) throw SchemaMismatch(field, "generated")
        }
    }
}

/** 读取一张表当前的全部列；表不存在或没有可见列时返回空映射。 */
internal suspend fun SqlSession.actualColumns(schema: String, name: String): Map<String, ActualColumn> =
    fetch(COLUMNS, SqlParameter.text(schema), SqlParameter.text(name)).many {
        text("name") to ActualColumn(
            type = text("type"),
            databaseType = text("database_type"),
            nullable = boolean("nullable"),
            primaryKey = boolean("primary_key"),
            generated = boolean("generated"),
        )
    }.toMap()

/** 把系统目录的 `pg_catalog` 类型名归一为实体标量类型；未知或非目录类型返回 null。 */
internal fun scalarTypeOf(catalogType: String): ScalarType? = when (catalogType) {
    "text", "varchar" -> ScalarType.STRING
    "int4" -> ScalarType.INT
    "int8" -> ScalarType.LONG
    "bool" -> ScalarType.BOOLEAN
    else -> null
}
