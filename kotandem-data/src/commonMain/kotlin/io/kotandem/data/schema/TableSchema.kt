package io.kotandem.data.schema

/** 表达实体支持的标量类型，具体数据库类型由适配器匹配。 */
enum class ScalarType { STRING, INT, LONG, BOOLEAN }

/** 一项实体投影的物理列名、值类型与写入要求；[generated] 表示期望由数据库生成表达式或标识列提供值。 */
class ColumnSchema(
    val name: String,
    val type: ScalarType,
    val nullable: Boolean,
    val writable: Boolean,
    val generated: Boolean = false,
)

/** 声明一张表的单列主键和需要验证的投影。未映射的列不参与比对。 */
class TableSchema(val table: String, val key: String, columns: List<ColumnSchema>) {
    val columns = columns.toList()

    init {
        val identifier = Regex("[a-z][a-z0-9_]{0,62}")
        val parts = table.split('.')
        require(parts.size == 2 && parts.all(identifier::matches))
        require(this.columns.all { identifier.matches(it.name) })
        require(this.columns.distinctBy { it.name }.size == this.columns.size)
        require(this.columns.any { it.name == key && !it.nullable && !it.writable })
    }
}
