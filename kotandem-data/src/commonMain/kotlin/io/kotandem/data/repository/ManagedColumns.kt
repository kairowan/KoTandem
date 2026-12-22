package io.kotandem.data.repository

import io.kotandem.data.dialect.SqlDialect

/**
 * Project Name: KoTandem
 * Class Name: ManagedColumns
 * Description: 声明由仓储维护的版本、删除标记与时间字段，禁止通过普通赋值覆盖。
 */
class ManagedColumns(
    internal val version: Column<Long>? = null,
    internal val deleted: Column<Boolean>? = null,
    private val createdAt: Column<Long>? = null,
    private val updatedAt: Column<Long>? = null,
) {
    internal val columns: List<Column<*>> get() = listOfNotNull(version, deleted, createdAt, updatedAt)

    internal fun initial(dialect: SqlDialect): Map<Column<*>, String> = buildMap {
        version?.let { put(it, "0") }
        deleted?.let { put(it, "FALSE") }
        createdAt?.let { put(it, dialect.currentTimestampMillis()) }
        updatedAt?.let { put(it, dialect.currentTimestampMillis()) }
    }

    internal fun changes(dialect: SqlDialect, fields: Map<Column<*>, String>): List<Pair<String, String>> = listOfNotNull(
        version?.let { fields.getValue(it) to "${fields.getValue(it)} + 1" },
        updatedAt?.let { fields.getValue(it) to dialect.currentTimestampMillis() },
    )

    init {
        require(columns.size == columns.distinct().size) { "Duplicate managed column" }
    }

    internal fun active(fields: Map<Column<*>, String>): String? = deleted?.let { "${fields.getValue(it)} = FALSE" }

    internal fun guard(dialect: SqlDialect, expected: Long?, placeholder: Int): String {
        require((version != null) == (expected != null)) { "Expected version must match table policy" }
        return if (version == null) "" else {
            " AND ${dialect.quoteIdentifier(version.name)} = ${dialect.placeholder(placeholder)}"
        }
    }
}
