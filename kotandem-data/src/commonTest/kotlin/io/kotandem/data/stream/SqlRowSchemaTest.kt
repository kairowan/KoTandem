package io.kotandem.data.stream

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: SqlRowSchemaTest
 * Description: 验证流式结果模式复制列名、拒绝重名、校验行宽，并让行值脱离调用方可变列表。
 */
class SqlRowSchemaTest {
    @Test
    fun copiesColumnsAndDetachesRowsFromMutableInputs() {
        val columns = mutableListOf("id", "name")
        val schema = SqlRowSchema(columns)
        columns[0] = "changed"
        val values = mutableListOf<String?>("7", null)
        val row = schema.row(values)
        values[0] = "changed"
        assertEquals(listOf("id", "name"), schema.columns)
        assertEquals(7L, row.long("id"))
        assertNull(row.textOrNull("name"))
        assertFailsWith<IllegalStateException> { row.int("missing") }
    }

    @Test
    fun rejectsDuplicateColumnsAndMismatchedWidths() {
        assertFailsWith<IllegalStateException> { SqlRowSchema(listOf("id", "id")) }
        val schema = SqlRowSchema(listOf("id", "name"))
        assertFailsWith<IllegalStateException> { schema.row(listOf("1")) }
        assertFailsWith<IllegalStateException> { schema.row(listOf("1", "Ada", "extra")) }
        assertFailsWith<IllegalStateException> { schema.row(listOf("not-a-number", "Ada")).int("id") }
    }
}
