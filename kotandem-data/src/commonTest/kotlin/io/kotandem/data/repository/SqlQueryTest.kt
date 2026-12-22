package io.kotandem.data.repository

import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.SqlSession
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: SqlQueryTest
 * Description: 验证联表条件和分页参数顺序、结果别名映射、批量写入及执行前校验。
 */
class SqlQueryTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val label = Column<String?>("label", SqlParameter::text)
    private val items = SqlTable("items", id, listOf(id, label), setOf(label)) { long("id") to textOrNull("label") }
    private val tagId = Column<Long>("id", SqlParameter::long)
    private val itemId = Column<Long>("item_id", SqlParameter::long)
    private val tags = SqlTable("tags", tagId, listOf(tagId, itemId), setOf(itemId)) { long("id") }
    private val calls = mutableListOf<Pair<String, List<String?>>>()
    private var response = SqlResult(emptyList(), emptyList())
    private val session = object : SqlSession {
        override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
            calls.add(sql to parameters.map { it.encoded })
            return response
        }

        override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = error("Expected fetch")
    }
    private val records = session.repository(items)

    @Test
    fun chainedJoinsBindInOrderAndOnlySelectRequestedFields() = runTest {
        val voteId = Column<Long>("id", SqlParameter::long)
        val tag = Column<Long>("tag_id", SqlParameter::long)
        val votes = SqlTable("votes", voteId, listOf(voteId, tag), emptySet()) { long("id") }
        val base = records.innerJoin(tags, id, itemId) { gt(tagId, 3L) }
        val joined = base.leftJoin(votes, tagId, tag) { ne(voteId, 4L) }
        val input = "Ada' OR 1=1 --"
        response = SqlResult(listOf("p1", "p0"), listOf(listOf(null, "5")))
        val selected = joined.select(id, voteId) { this[id] to getOrNull(voteId) }.list { eq(label, input) }
        assertEquals(5L to null, selected.single())
        val (sql, params) = calls.single()
        assertContains(sql, """SELECT l."id" AS p0, t2_."id" AS p1 FROM "items" l""")
        assertContains(sql, """INNER JOIN "tags" r ON l."id" = r."item_id" AND r."id" > $1""")
        assertContains(sql, """LEFT JOIN "votes" t2_ ON r."id" = t2_."tag_id" AND t2_."id" <> $2""")
        assertContains(sql, """WHERE l."label" = $3 ORDER BY l."id", r."id", t2_."id" LIMIT $4 OFFSET $5""")
        assertFalse(input in sql)
        assertEquals(listOf("3", "4", input, "50", "0"), params)
        response = SqlResult(listOf("p0"), listOf(listOf("2")))
        assertEquals(2L, base.count())
        assertFalse("votes" in calls.last().first)
        assertEquals(listOf("3", "1", "0"), calls.last().second)
        response = SqlResult(listOf("p0"), listOf(listOf(null)))
        assertFailsWith<IllegalStateException> { joined.select(voteId) { this[voteId] }.list() }
        assertNull(joined.select(voteId) { getOrNull(voteId) }.list().single())
    }

    @Test
    fun groupsOnlyProjectedColumnsAndSortsBySelectedAggregate() = runTest {
        val total = countDistinct(tagId)
        val query = records.leftJoin(tags, id, itemId).select(label, total) { this[label] to this[total] }
        response = SqlResult(listOf("p1", "p0"), listOf(listOf("7", "B"), listOf("0", null)))
        val page = query.page(size = 1) {
            gt(id, 1L)
            orderBy(total, descending = true)
        }
        assertEquals("B" to 7L, page.items.single())
        assertEquals(1L, page.nextOffset)
        val sql = calls.single().first
        assertContains(sql, """SELECT l."label" AS p0, COUNT(DISTINCT r."id") AS p1""")
        assertContains(sql, """WHERE l."id" > $1 GROUP BY l."label" ORDER BY p1 DESC, l."label" LIMIT $2 OFFSET $3""")
        assertFailsWith<IllegalArgumentException> { query.list { orderBy(id) } }
        assertFailsWith<IllegalArgumentException> { query.list { orderBy(countOf()) } }
        assertFailsWith<IllegalArgumentException> { records.select(id, id) { this[id] } }
        assertFailsWith<IllegalArgumentException> { records.select(tagId) { this[tagId] } }
        assertFailsWith<IllegalArgumentException> { records.select(countOf(tagId)) { 1 } }
        assertFailsWith<IllegalArgumentException> { records.select { 1 } }
        assertEquals(1, calls.size)
    }

    @Test
    fun aggregateChecksAliasesNullsAndOverflow() = runTest {
        val sum = sumOf(id)
        val query = records.select(sum) { this[sum] }
        response = SqlResult(listOf("p0"), listOf(listOf(null)))
        assertNull(query.list().single())
        assertFalse("ORDER BY" in calls.single().first)
        assertFalse("GROUP BY" in calls.single().first)
        response = SqlResult(listOf("p0"), listOf(listOf("9223372036854775808")))
        assertFailsWith<IllegalStateException> { query.list() }
        response = SqlResult(listOf("wrong"), emptyList())
        assertFailsWith<IllegalStateException> { query.list() }
        response = SqlResult(listOf("p0"), listOf(listOf("7")))
        assertFailsWith<IllegalArgumentException> { records.select(id) { this[label] }.list() }
    }

    @Test
    fun bindsOnThenGroupsThenPageAndDecodesByAlias() = runTest {
        val input = "' OR 1=1 --"
        val joined = records.leftJoin(tags, id, itemId) { gt(tagId, 2L) }
        response = SqlResult(listOf("r0", "l1", "r1", "l0"), listOf(
            listOf("8", input, "1", "1"),
            listOf(null, null, null, "2"),
        ))
        val page = joined.page(size = 1, offset = 7) {
            or {
                inList(label, listOf(null, input))
                and {
                    ge(id, 3L)
                    lt(id, 9L)
                }
            }
            orderBy(label)
        }
        assertEquals((1L to input) to 8L, page.items.single())
        assertEquals(8L, page.nextOffset)
        val (sql, params) = calls.single()
        assertFalse(input in sql)
        assertContains(sql, """ON l."id" = r."item_id" AND r."id" > $1""")
        assertContains(sql, """WHERE ((l."label" IN ($2) OR l."label" IS NULL) OR (l."id" >= $3 AND l."id" < $4))""")
        assertContains(sql, """ORDER BY l."label" ASC, l."id", r."id" LIMIT $5 OFFSET $6""")
        assertEquals(listOf("2", input, "3", "9", "2", "7"), params)
        assertNull(joined.list { isNull(tagId) }.last().second)
        assertEquals(listOf("2", "50", "0"), calls.last().second)
        response = SqlResult(listOf("l0", "l1", "r0", "r0"), emptyList())
        assertFailsWith<IllegalStateException> { joined.list() }
    }

    @Test
    fun rejectsInvalidQueriesBeforeFetch() = runTest {
        assertFailsWith<IllegalArgumentException> { records.leftJoin(tags, tagId, itemId) }
        assertFailsWith<IllegalArgumentException> { records.innerJoin(items, id, id) }
        assertFailsWith<IllegalArgumentException> { records.list { eq(tagId, 1L) } }
        assertFailsWith<IllegalArgumentException> { records.list { orderBy(itemId) } }
        assertFailsWith<IllegalArgumentException> { records.list { or { } } }
        assertFailsWith<IllegalArgumentException> { records.list { inList(id, List(1001) { it.toLong() }) } }
        assertFailsWith<IllegalArgumentException> { records.page(size = 0) }
        assertFailsWith<IllegalArgumentException> { records.page(size = 1001) }
        assertFailsWith<IllegalArgumentException> { records.page(offset = Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { records.list(offset = -1) }
        assertEquals(0, calls.size)
    }

    @Test
    fun validatesEntireBatchBeforeSingleInsert() = runTest {
        assertEquals(0, records.insertAll(emptyList<Long>(), { it }) { })
        val rows = listOf(1L, 2L)
        assertFailsWith<IllegalArgumentException> { records.insertAll(rows, { it }) { set(id, it) } }
        assertFailsWith<IllegalArgumentException> { records.insertAll(rows, { it }) { if (it == 1L) set(label, null) } }
        assertFailsWith<IllegalArgumentException> { records.insertAll(List(1001) { 1L }, { it }) { } }
        assertEquals(0, calls.size)
        response = SqlResult(listOf("inserted"), listOf(listOf("1"), listOf("1")))
        assertEquals(2, records.insertAll(rows, { it }) { set(label, if (it == 1L) "Ada" else null) })
        val (sql, params) = calls.single()
        assertContains(sql, """INSERT INTO "items" ("id", "label") VALUES ($1, $2), ($3, $4)""")
        assertEquals(listOf("1", "Ada", "2", null), params)
    }

    @Test
    fun batchUpdateBindsValuesOnceAndRejectsAmbiguousWrites() = runTest {
        assertEquals(0, records.updateAll(emptyList<Long>(), { it }) { })
        assertFailsWith<IllegalArgumentException> { records.updateAll(listOf(1L), { it }) { } }
        assertFailsWith<IllegalArgumentException> {
            records.updateAll(listOf(1L, 1L), { it }) { set(label, "one") }
        }
        assertEquals(0, calls.size)
        response = SqlResult(listOf("updated"), listOf(listOf("1")))
        val rows = listOf(1L to "O'Connor", 2L to null)
        assertEquals(1, records.updateAll(rows, { it.first }) { set(label, it.second) })
        val (sql, params) = calls.single()
        assertContains(sql, """CASE "id" WHEN $1 THEN $2 WHEN $3 THEN $4 ELSE "label" END WHERE "id" IN ($5, $6)""")
        assertEquals(listOf("1", "O'Connor", "2", null, "1", "2"), params)
    }

    @Test
    fun managedFieldsAndExpectedVersionsAreCheckedBeforeExecution() = runTest {
        val version = Column<Long>("revision", SqlParameter::long)
        val fields = listOf(id, label, version)
        val policy = ManagedColumns(version = version)
        assertFailsWith<IllegalArgumentException> {
            SqlTable("items", id, fields, setOf(version), policy) { long("id") }
        }
        assertFailsWith<IllegalArgumentException> { ManagedColumns(createdAt = version, updatedAt = version) }
        val guarded = session.repository(SqlTable("items", id, fields, setOf(label), policy) { long("id") })
        assertFailsWith<IllegalArgumentException> { guarded.insert(1L) { set(version, 3L) } }
        assertFailsWith<IllegalArgumentException> { guarded.updateById(1L) { set(label, null) } }
        assertFailsWith<IllegalArgumentException> { guarded.deleteById(1L) }
        assertFailsWith<IllegalArgumentException> { guarded.updateAll(listOf(1L), { it }) { set(label, null) } }
        assertFailsWith<IllegalArgumentException> { records.deleteById(1L, 0L) }
        assertEquals(0, calls.size)
    }
}
