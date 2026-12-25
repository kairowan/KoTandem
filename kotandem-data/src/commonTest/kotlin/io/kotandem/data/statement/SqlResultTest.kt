package io.kotandem.data.statement

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: SqlResultTest
 * Description: 验证按列名投影、严格基数、可空字段和转换错误脱敏。
 */
class SqlResultTest {
    @Test
    fun checksMetadataEvenWithoutRows() {
        val empty = SqlResult(listOf("id"), emptyList())
        assertNull(empty.oneOrNull { long("id") })
        assertFailsWith<IllegalStateException> { empty.one { long("id") } }
        assertFailsWith<IllegalStateException> { empty.many(listOf("name")) { text("name") } }
        assertFailsWith<IllegalStateException> { SqlResult(listOf("id", "id"), emptyList()).many { long("id") } }
        val repeated = listOf("id", "id")
        assertFailsWith<IllegalStateException> { SqlResult(repeated, emptyList()).oneOrNull(repeated) { long("id") } }
        val projected = SqlResult(listOf("id", "name"), emptyList())
        assertFailsWith<IllegalStateException> { projected.oneOrNull(repeated) { long("id") } }
    }

    @Test
    fun distinguishesNullMissingAndInvalidValues() {
        val rows = SqlResult(listOf("name", "id"), listOf(listOf(null, "42"), listOf("private", "7")))
        assertEquals(listOf(42L, 7L), rows.many(listOf("id", "name")) { long("id") })
        assertEquals(listOf(null, "private"), rows.many { textOrNull("name") })
        assertFailsWith<IllegalStateException> { rows.oneOrNull { long("id") } }
        assertFailsWith<IllegalStateException> { rows.many { text("name") } }
        assertFailsWith<IllegalStateException> { rows.many { textOrNull("missing") } }
        val error = assertFailsWith<IllegalStateException> { rows.many { intOrNull("name") } }
        assertFalse("private" in error.toString())
        assertFalse("private" in SqlParameter.text("private").toString())
    }
}
