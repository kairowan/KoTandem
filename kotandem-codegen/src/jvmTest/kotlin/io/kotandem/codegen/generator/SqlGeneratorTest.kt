package io.kotandem.codegen.generator

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: SqlGeneratorTest
 * Description: 检查命名参数、PostgreSQL 词法边界与生成方法的类型和返回约定。
 */
class SqlGeneratorTest {
    @Test
    fun bindsOnlyExecutableTokensAndReusesIndices() {
        val sql = """SELECT :after::bigint, :id, :after, ':id'';:after', ":id", $$:id$$
            /* :id /* :after */ */ -- :id
        """.trimIndent()
        assertEquals(sql.replace(":after::bigint, :id, :after", "$2::bigint, $1, $2"), bindSql(sql, listOf("id", "after")))
    }

    @Test
    fun rejectsBrokenOrAmbiguousQueries() {
        for (sql in listOf("SELECT :missing", "SELECT 1", "SELECT $1", "SELECT :id; DELETE FROM x",
            "SELECT :id /*", "SELECT :id, 'oops", "SELECT :id, \$\$open", "SELECT :id_other")) {
            assertFailsWith<IllegalArgumentException> { bindSql(sql, listOf("id")) }
        }
        assertFailsWith<IllegalArgumentException> { renderQuery("-- name: bad :one\nSELECT 1") }
        assertFailsWith<IllegalArgumentException> {
            renderQuery("-- name: bad :one\n-- columns: id:Int id:Long\nSELECT 1")
        }
    }

    @Test
    fun generatesTypedProjectionsWithoutInterpolatingValues() {
        val query = """
            -- name: readChanges :many
            -- params: after:Long?
            -- columns: event_id:Long avatar:String?
            SELECT event_id, avatar FROM events WHERE event_id > :after::bigint
        """.trimIndent()
        val (_, kotlin) = renderQuery(query)
        assertContains(kotlin, "readChanges(after: Long?): List<ReadChangesRow>")
        assertContains(kotlin, "SqlParameter.long(after)")
        assertContains(kotlin, "eventId = long(\"event_id\")")
        assertContains(kotlin, "avatar = textOrNull(\"avatar\")")
    }
}
