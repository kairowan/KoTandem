package io.kotandem.data.schema

/** 当前数据库表中的一列结构描述；[type] 为适配器归一后的实体标量类型，[databaseType] 为驱动返回的规范类型名。 */
class SchemaColumnSnapshot(
    val name: String,
    val type: ScalarType?,
    val databaseType: String,
    val nullable: Boolean,
    val primaryKey: Boolean,
    val generated: Boolean,
) {
    init {
        require(name.isNotBlank() && '\u0000' !in name) { "Invalid schema column snapshot name" }
        require(databaseType.isNotBlank() && '\u0000' !in databaseType) { "Invalid schema column snapshot type" }
    }
}

/** 当前数据库中的一张表及其全部列；允许包含实体未声明的额外列，不包含列值。 */
class SchemaTableSnapshot(val table: String, columns: List<SchemaColumnSnapshot>) {
    val columns = columns.toList()

    init {
        require(table.isNotBlank() && '\u0000' !in table) { "Invalid schema table snapshot name" }
        require(this.columns.distinctBy { it.name }.size == this.columns.size) { "Duplicate schema column snapshot" }
    }
}

/** 期望表声明与当前快照之间的差异种类；表级差异没有列名。 */
enum class SchemaDifferenceKind {
    MISSING_TABLE,
    UNEXPECTED_TABLE,
    MISSING_COLUMN,
    UNEXPECTED_COLUMN,
    TYPE,
    NULLABILITY,
    PRIMARY_KEY,
    GENERATED,
}

/**
 * 一条结构差异描述。[expected] 与 [actual] 只包含标量类型名、目录类型名或布尔文本，
 * 不包含列数据、SQL 文本、连接配置或驱动异常消息。
 */
data class SchemaDifference(
    val table: String,
    val column: String?,
    val kind: SchemaDifferenceKind,
    val expected: String? = null,
    val actual: String? = null,
)

/**
 * 比较实体声明的 [TableSchema] 与实际目录快照，按固定顺序给出缺失表、额外表以及列级差异。
 *
 * 纯内存计算，不连接数据库。期望主键取 [TableSchema.key] 的单列；期望生成列取
 * [ColumnSchema.generated]。缺失的表只报告一条表级差异，不再逐列展开。列按期望顺序比较，
 * 多出的表与列按快照中的原顺序报告；同一列可能同时有类型、可空、主键和生成列差异。
 */
class SchemaDiff(expected: List<TableSchema>, actual: List<SchemaTableSnapshot>) {
    /** 按期望表顺序、列顺序以及未期望对象顺序排列的差异；空列表表示结构一致。 */
    val differences: List<SchemaDifference>

    init {
        require(actual.distinctBy { it.table }.size == actual.size) { "Duplicate schema table snapshot" }
        val snapshots = actual.associateBy { it.table }
        val result = mutableListOf<SchemaDifference>()
        for (table in expected) {
            val snapshot = snapshots[table.table]
            if (snapshot == null) {
                result.add(SchemaDifference(table.table, null, SchemaDifferenceKind.MISSING_TABLE))
                continue
            }
            val columns = snapshot.columns.associateBy { it.name }
            for (column in table.columns) {
                val found = columns[column.name]
                if (found == null) {
                    result.add(
                        SchemaDifference(
                            table.table, column.name, SchemaDifferenceKind.MISSING_COLUMN,
                            expected = column.type.name,
                        )
                    )
                    continue
                }
                if (found.type != column.type) {
                    result.add(
                        SchemaDifference(
                            table.table, column.name, SchemaDifferenceKind.TYPE,
                            expected = column.type.name, actual = found.databaseType,
                        )
                    )
                }
                if (found.nullable != column.nullable) {
                    result.add(
                        SchemaDifference(
                            table.table, column.name, SchemaDifferenceKind.NULLABILITY,
                            expected = column.nullable.toString(), actual = found.nullable.toString(),
                        )
                    )
                }
                val expectedPrimary = column.name == table.key
                if (found.primaryKey != expectedPrimary) {
                    result.add(
                        SchemaDifference(
                            table.table, column.name, SchemaDifferenceKind.PRIMARY_KEY,
                            expected = expectedPrimary.toString(), actual = found.primaryKey.toString(),
                        )
                    )
                }
                if (found.generated != column.generated) {
                    result.add(
                        SchemaDifference(
                            table.table, column.name, SchemaDifferenceKind.GENERATED,
                            expected = column.generated.toString(), actual = found.generated.toString(),
                        )
                    )
                }
            }
            val declared = table.columns.mapTo(mutableSetOf()) { it.name }
            for (column in snapshot.columns) {
                if (column.name !in declared) {
                    result.add(
                        SchemaDifference(
                            table.table, column.name, SchemaDifferenceKind.UNEXPECTED_COLUMN,
                            actual = column.databaseType,
                        )
                    )
                }
            }
        }
        val declaredTables = expected.mapTo(mutableSetOf()) { it.table }
        for (snapshot in actual) {
            if (snapshot.table !in declaredTables) {
                result.add(SchemaDifference(snapshot.table, null, SchemaDifferenceKind.UNEXPECTED_TABLE))
            }
        }
        differences = result.toList()
    }

    /** 是否没有表或列的结构差异。 */
    val matches: Boolean get() = differences.isEmpty()
}
