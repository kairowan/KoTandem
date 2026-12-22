package io.kotandem.data.repository

import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: CursorPagingTest
 * Description: 验证键集游标的排序方向、探测行、参数绑定、空页以及投影和联表查询。
 */
class CursorPagingTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val label = Column<String?>("label", SqlParameter::text)
    private val items = SqlTable("items", id, listOf(id, label), setOf(label)) { long("id") to textOrNull("label") }
    private val tagId = Column<Long>("id", SqlParameter::long)
    private val itemId = Column<Long>("item_id", SqlParameter::long)
    private val tags = SqlTable("tags", tagId, listOf(tagId, itemId), setOf(itemId)) { long("id") }
    private val session = RecordingSession()
    private val records = session.repository(items)

    private fun itemRows(vararg rows: Pair<Long, String?>): SqlResult =
        SqlResult(listOf("id", "label"), rows.map { listOf(it.first.toString(), it.second) })

    @Test
    fun ascendingCursorUsesReturnedKeysAndProbesOneExtraRow() = runTest {
        session.onFetch = { _, _ -> itemRows(1L to "a", 2L to "b", 3L to "c") }
        val first = records.cursorBy(id, size = 2, keyOf = { it.first })
        assertEquals(listOf(1L to "a", 2L to "b"), first.items)
        assertEquals(2L, first.nextCursor)
        assertTrue(first.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" ORDER BY "id" ASC LIMIT $1""",
            session.calls.single().first,
        )
        assertEquals(listOf("3"), session.calls.single().second)

        session.onFetch = { _, _ -> itemRows(3L to "c", 4L to "d", 5L to "e") }
        val second = records.cursorBy(id, size = 2, after = 2L, keyOf = { it.first })
        assertEquals(listOf(3L to "c", 4L to "d"), second.items)
        assertEquals(4L, second.nextCursor)
        assertTrue(second.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" WHERE "id" > $1 ORDER BY "id" ASC LIMIT $2""",
            session.calls.last().first,
        )
        assertEquals(listOf("2", "3"), session.calls.last().second)

        session.onFetch = { _, _ -> itemRows(5L to "e", 6L to "f") }
        val last = records.cursorBy(id, size = 2, after = 4L, keyOf = { it.first })
        assertEquals(listOf(5L to "e", 6L to "f"), last.items)
        assertNull(last.nextCursor)
        assertFalse(last.hasMore)
        assertEquals(listOf("4", "3"), session.calls.last().second)
        assertEquals(3, session.calls.size)
    }

    @Test
    fun descendingCursorStartsWithoutPredicateThenUsesLessThan() = runTest {
        session.onFetch = { _, _ -> itemRows(9L to "i", 8L to "h", 7L to "g") }
        val first = records.cursorBy(id, size = 2, descending = true, keyOf = { it.first })
        assertEquals(listOf(9L to "i", 8L to "h"), first.items)
        assertEquals(8L, first.nextCursor)
        assertTrue(first.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" ORDER BY "id" DESC LIMIT $1""",
            session.calls.single().first,
        )
        assertEquals(listOf("3"), session.calls.single().second)

        session.onFetch = { _, _ -> itemRows(6L to "f", 5L to "e") }
        val last = records.cursorBy(id, size = 2, after = 8L, descending = true, keyOf = { it.first })
        assertEquals(listOf(6L to "f", 5L to "e"), last.items)
        assertNull(last.nextCursor)
        assertFalse(last.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" WHERE "id" < $1 ORDER BY "id" DESC LIMIT $2""",
            session.calls.last().first,
        )
        assertEquals(listOf("8", "3"), session.calls.last().second)
    }

    @Test
    fun emptyPagesDefaultToFiftyAndShortPagesHaveNoCursor() = runTest {
        session.onFetch = { _, _ -> itemRows(1L to "a") }
        val single = records.cursorBy(id, keyOf = { it.first })
        assertEquals(listOf(1L to "a"), single.items)
        assertNull(single.nextCursor)
        assertFalse(single.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" ORDER BY "id" ASC LIMIT $1""",
            session.calls.last().first,
        )
        assertEquals(listOf("51"), session.calls.last().second)

        session.onFetch = { _, _ -> itemRows() }
        val empty = records.cursorBy(id, after = 7L, keyOf = { it.first })
        assertTrue(empty.items.isEmpty())
        assertNull(empty.nextCursor)
        assertFalse(empty.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" WHERE "id" > $1 ORDER BY "id" ASC LIMIT $2""",
            session.calls.last().first,
        )
        assertEquals(listOf("7", "51"), session.calls.last().second)
    }

    @Test
    fun cursorBindsFilterValuesAndHandlesNullPredicates() = runTest {
        val input = "' OR 1=1 --"
        session.onFetch = { _, _ -> itemRows(7L to "x", 8L to "y", 9L to "z") }
        val page = records.cursorBy(id, size = 2, after = 6L, keyOf = { it.first }) {
            eq(label, input)
            gt(id, 3L)
        }
        assertEquals(listOf(7L to "x", 8L to "y"), page.items)
        assertEquals(8L, page.nextCursor)
        val (sql, params) = session.calls.last()
        assertFalse(input in sql)
        assertEquals(
            """SELECT "id", "label" FROM "items" WHERE "label" = $1 AND "id" > $2 AND "id" > $3 """ +
                """ORDER BY "id" ASC LIMIT $4""",
            sql,
        )
        assertEquals(listOf(input, "3", "6", "3"), params)

        session.onFetch = { _, _ -> itemRows(5L to null, 6L to null) }
        val nulls = records.cursorBy(id, size = 1, after = 4L, keyOf = { it.first }) { isNull(label) }
        assertEquals(listOf(5L to null), nulls.items)
        assertEquals(5L, nulls.nextCursor)
        assertTrue(nulls.hasMore)
        assertEquals(
            """SELECT "id", "label" FROM "items" WHERE "label" IS NULL AND "id" > $1 """ +
                """ORDER BY "id" ASC LIMIT $2""",
            session.calls.last().first,
        )
        assertEquals(listOf("4", "2"), session.calls.last().second)
    }

    @Test
    fun stringCursorValuesAreBoundNotConcatenated() = runTest {
        val key = Column<String>("username", SqlParameter::text)
        val name = Column<String?>("name", SqlParameter::text)
        val users = SqlTable("users", key, listOf(key, name), setOf(name)) {
            text("username") to textOrNull("name")
        }
        val input = "x' OR '1'='1"
        session.onFetch = { _, _ -> SqlResult(listOf("username", "name"), listOf(listOf("zz", "Zed"))) }
        val page = session.repository(users).cursorBy(key, size = 2, after = input, keyOf = { it.first })
        assertEquals(listOf("zz" to "Zed"), page.items)
        assertNull(page.nextCursor)
        val (sql, params) = session.calls.single()
        assertFalse(input in sql)
        assertEquals(
            """SELECT "username", "name" FROM "users" WHERE "username" > $1 """ +
                """ORDER BY "username" ASC LIMIT $2""",
            sql,
        )
        assertEquals(listOf(input, "3"), params)
    }

    @Test
    fun projectionsAndJoinsQualifyTheCursorColumn() = runTest {
        val projected = records.select(id, label) { this[id] to this[label] }
        session.onFetch = { _, _ ->
            SqlResult(listOf("p0", "p1"), listOf(listOf("11", "p"), listOf("12", "q")))
        }
        val page = projected.cursorBy(id, size = 1, keyOf = { it.first })
        assertEquals(listOf(11L to "p"), page.items)
        assertEquals(11L, page.nextCursor)
        assertTrue(page.hasMore)
        assertEquals(
            """SELECT "id" AS p0, "label" AS p1 FROM "items" ORDER BY "id" ASC LIMIT $1""",
            session.calls.last().first,
        )
        assertEquals(listOf("2"), session.calls.last().second)

        val joined = records.innerJoin(tags, id, itemId)
        session.onFetch = { _, _ ->
            SqlResult(
                listOf("l0", "l1", "r0", "r1"),
                listOf(listOf("1", "a", "5", "1"), listOf("2", "b", "6", "2")),
            )
        }
        val joinedPage = joined.cursorBy(tagId, size = 1, after = 4L, keyOf = { it.second })
        assertEquals((1L to "a") to 5L, joinedPage.items.single())
        assertEquals(5L, joinedPage.nextCursor)
        assertTrue(joinedPage.hasMore)
        val joinedSql = session.calls.last().first
        assertContains(joinedSql, """INNER JOIN "tags" r ON l."id" = r."item_id" WHERE r."id" > $1""")
        assertContains(joinedSql, """ORDER BY r."id" ASC LIMIT $2""")
        assertEquals(listOf("4", "2"), session.calls.last().second)
    }

    @Test
    fun rejectsGroupedQueriesExplicitOrderAndInvalidInputs() = runTest {
        val total = countDistinct(tagId)
        val grouped = records.leftJoin(tags, id, itemId).select(id, total) { this[id] to this[total] }
        assertFailsWith<IllegalArgumentException> { grouped.cursorBy(id, keyOf = { it.first }) }
        assertFailsWith<IllegalArgumentException> { records.cursorBy(id, keyOf = { it.first }) { orderBy(label) } }
        assertFailsWith<IllegalArgumentException> { records.cursorBy(id, size = 0, keyOf = { it.first }) }
        assertFailsWith<IllegalArgumentException> { records.cursorBy(id, size = 1001, keyOf = { it.first }) }
        assertFailsWith<IllegalArgumentException> { records.cursorBy(tagId, keyOf = { it.first }) }
        assertEquals(0, session.calls.size)
    }
}
