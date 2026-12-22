package io.kotandem.data.stream

import io.kotandem.data.statement.SqlRow

/**
 * Project Name: KoTandem
 * Class Name: SqlRowSchema
 * Description: 复制一次流式查询的列名并验证唯一性，只构建一次列索引后逐行生成脱离驱动的 SqlRow。
 *
 * [columns] 是防御性复制后的稳定列顺序；重名列会让按列名读取产生歧义，构造时即拒绝。
 * 每行文本值同样复制，调用方可以在构造 [SqlRow] 后安全释放驱动的 PGresult。
 */
class SqlRowSchema(columns: List<String>) {
    val columns: List<String> = columns.toList()
    private val indices: Map<String, Int> = this.columns.withIndex().associate { it.value to it.index }

    init {
        check(indices.size == this.columns.size) { "Duplicate SQL column, use an alias" }
    }

    /** 验证一行宽度与列数后构造 [SqlRow]；传入列表会被复制，不保留调用方的可变引用。 */
    fun row(values: List<String?>): SqlRow {
        check(values.size == columns.size) { "Unexpected SQL row width" }
        return SqlRow(indices, values.toList())
    }
}
