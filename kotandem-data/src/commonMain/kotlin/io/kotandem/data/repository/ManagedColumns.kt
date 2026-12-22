package io.kotandem.data.repository

// 使用语句开始时间，同一条批量 SQL 的所有行共享时间戳。
private const val NOW_MILLIS = "floor(extract(epoch from statement_timestamp()) * 1000)::bigint"

/**
 * Project Name: KoTandem
 * Class Name: ManagedColumns
 * Description: 声明由仓储维护的版本、删除标记与时间字段，禁止通过普通赋值覆盖。
 */
class ManagedColumns(
    internal val version: Column<Long>? = null,
    internal val deleted: Column<Boolean>? = null,
    createdAt: Column<Long>? = null,
    updatedAt: Column<Long>? = null,
) {
    internal val initial = buildMap<Column<*>, String> {
        version?.let { put(it, "0") }
        deleted?.let { put(it, "FALSE") }
        createdAt?.let { put(it, NOW_MILLIS) }
        updatedAt?.let { put(it, NOW_MILLIS) }
    }
    internal val changes = listOfNotNull(
        version?.let { "${it.sql} = ${it.sql} + 1" },
        updatedAt?.let { "${it.sql} = $NOW_MILLIS" },
    )

    init {
        require(initial.size == listOfNotNull(version, deleted, createdAt, updatedAt).size) { "Duplicate managed column" }
    }

    internal fun active(fields: Map<Column<*>, String>): String? = deleted?.let { "${fields.getValue(it)} = FALSE" }

    internal fun guard(expected: Long?): String {
        require((version != null) == (expected != null)) { "Expected version must match table policy" }
        return if (version == null) "" else " AND ${version.sql} = \$2"
    }
}
