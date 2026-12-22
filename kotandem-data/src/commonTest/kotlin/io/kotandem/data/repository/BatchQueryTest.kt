package io.kotandem.data.repository

import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: BatchQueryTest
 * Description: 验证批量主键读取的分片、顺序恢复、去重、缺失编号和逻辑删除过滤。
 */
class BatchQueryTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val label = Column<String?>("label", SqlParameter::text)
    private val items = SqlTable("items", id, listOf(id, label), setOf(label)) { long("id") to textOrNull("label") }
    private val session = RecordingSession()
    private val records = session.repository(items)
    private val columns = listOf("id", "label")

    @Test
    fun emptyIdsSkipTheQuery() = runTest {
        val result = records.findByIds(emptyList()) { it.first }
        assertEquals(emptyList(), result)
        assertEquals(0, session.calls.size)
    }

    @Test
    fun resultsFollowFirstOccurrenceAndDropDuplicatesAndMissingIds() = runTest {
        session.onFetch = { _, _ ->
            SqlResult(columns, listOf(
                listOf("2", null),
                listOf("3", "c"),
                listOf("1", "a"),
            ))
        }
        val result = records.findByIds(listOf(3L, 1L, 3L, 9L, 2L, 1L)) { it.first }
        assertEquals(listOf(3L to "c", 1L to "a", 2L to null), result)
        val (sql, params) = session.calls.single()
        assertEquals("""SELECT "id", "label" FROM "items" WHERE "id" IN ($1, $2, $3, $4)""", sql)
        assertEquals(listOf("3", "1", "9", "2"), params)
    }

    @Test
    fun largeInputsAreSplitIntoChunksOfOneThousand() = runTest {
        session.onFetch = { _, params ->
            SqlResult(columns, params.reversed().map { listOf(it, "v$it") })
        }
        val ids = (1L..2500L).toList()
        val result = records.findByIds(ids) { it.first }
        assertEquals(ids.map { it to "v$it" }, result)
        assertEquals(3, session.calls.size)
        assertEquals((1L..1000L).map { it.toString() }, session.calls[0].second)
        assertEquals((1001L..2000L).map { it.toString() }, session.calls[1].second)
        assertEquals((2001L..2500L).map { it.toString() }, session.calls[2].second)
        assertEquals(1000, session.calls[0].first.count { it == '$' })
        assertEquals(1000, session.calls[1].first.count { it == '$' })
        assertEquals(500, session.calls[2].first.count { it == '$' })
        assertContains(session.calls[0].first, """WHERE "id" IN ($1, $2,""")
        assertContains(session.calls[2].first, """WHERE "id" IN ($1, $2,""")
    }

    @Test
    fun stringKeysAndDuplicateIdsAreBoundSafely() = runTest {
        val key = Column<String>("key", SqlParameter::text)
        val name = Column<String?>("name", SqlParameter::text)
        val accounts = SqlTable("accounts", key, listOf(key, name), setOf(name)) {
            text("key") to textOrNull("name")
        }
        val ids = listOf("O'Reilly", "x\"; DROP TABLE accounts;--", "O'Reilly")
        session.onFetch = { _, params ->
            SqlResult(listOf("key", "name"), params.map { listOf(it, "n-$it") })
        }
        val result = session.repository(accounts).findByIds(ids) { it.first }
        assertEquals(ids.distinct().map { it to "n-$it" }, result)
        val (sql, params) = session.calls.single()
        assertEquals("""SELECT "key", "name" FROM "accounts" WHERE "key" IN ($1, $2)""", sql)
        assertEquals(ids.distinct(), params)
        assertFalse(ids.first() in sql)
        assertFalse("DROP TABLE" in sql)
    }

    @Test
    fun logicalDeleteAndExplicitProjectionRemainInTheBatchQuery() = runTest {
        val removed = Column<Boolean>("removed", SqlParameter::boolean)
        val table = SqlTable(
            "items",
            id,
            listOf(id, label, removed),
            setOf(label),
            ManagedColumns(deleted = removed),
        ) { long("id") to textOrNull("label") }
        session.onFetch = { _, _ ->
            SqlResult(listOf("id", "label", "removed"), listOf(listOf("7", "g", "f")))
        }
        val result = session.repository(table).findByIds(listOf(7L, 8L)) { it.first }
        assertEquals(listOf(7L to "g"), result)
        val (sql, params) = session.calls.single()
        assertEquals(
            """SELECT "id", "label", "removed" FROM "items" WHERE "id" IN ($1, $2) AND "removed" = FALSE""",
            sql,
        )
        assertEquals(listOf("7", "8"), params)
    }

    @Test
    fun aMismatchedKeyExtractorFailsInsteadOfSilentlyDroppingRows() = runTest {
        session.onFetch = { _, _ -> SqlResult(columns, listOf(listOf("1", "a"))) }
        assertFailsWith<IllegalStateException> { records.findByIds(listOf(1L)) { 2L } }
    }
}
