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
 * Class Name: UserStatus
 * Description: 验证非原始类型列编码被正确绑定为参数的测试状态枚举。
 */
private enum class UserStatus { ACTIVE, SUSPENDED }

/**
 * Project Name: KoTandem
 * Class Name: TypedQueryTest
 * Description: 验证类型安全查询的类型编码、空值、分组、排序、分页、逻辑删除与既有筛选规则的一致性。
 */
class TypedQueryTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val status = Column<UserStatus>("status") { SqlParameter.text(it.name.lowercase()) }
    private val age = Column<Int?>("age", SqlParameter::int)
    private val name = Column<String>("name", SqlParameter::text)
    private val nickname = Column<String?>("nickname", SqlParameter::text)
    private val createdAt = Column<Long>("created_at", SqlParameter::long)
    private val removed = Column<Boolean>("removed", SqlParameter::boolean)
    private val users = SqlTable(
        "users",
        id,
        listOf(id, status, age, name, nickname, createdAt, removed),
        setOf(status, age, name, nickname),
        ManagedColumns(deleted = removed),
    ) { long("id") to text("name") }
    private val session = RecordingSession()

    private fun respond() {
        session.onFetch = { _, _ ->
            SqlResult(
                listOf("id", "status", "age", "name", "nickname", "created_at", "removed"),
                listOf(listOf("7", "ACTIVE", "20", "Ada", null, "100", "f")),
            )
        }
    }

    @Test
    fun typedQueryBuildsEncodedPredicatesOrderingAndPaging() = runTest {
        respond()
        val rows = session.query(users) {
            where {
                status eq UserStatus.ACTIVE
                age gte 18
                name like "A%"
                or {
                    nickname.isNull()
                    nickname inList listOf(null, "Ada' OR 1=1 --")
                }
            }
            orderBy(createdAt.desc(), id.asc())
            limit(20)
            offset(40)
        }.list()
        assertEquals(listOf(7L to "Ada"), rows)
        val (sql, params) = session.calls.single()
        assertEquals(
            """SELECT "id", "status", "age", "name", "nickname", "created_at", "removed" FROM "users" """ +
                """WHERE "removed" = FALSE AND "status" = $1 AND "age" >= $2 AND "name" LIKE $3 """ +
                """AND ("nickname" IS NULL OR ("nickname" IN ($4) OR "nickname" IS NULL)) """ +
                """ORDER BY "created_at" DESC, "id" ASC LIMIT $5 OFFSET $6""",
            sql,
        )
        assertEquals(listOf("active", "18", "A%", "Ada' OR 1=1 --", "20", "40"), params)
        assertFalse("ACTIVE" in sql)
        assertFalse("Ada' OR 1=1 --" in sql)
    }

    @Test
    fun typedWhereMatchesLegacySelectionAndKeepsDefaultKeyOrdering() = runTest {
        respond()
        val legacy = session.repository(users).list(limit = 20, offset = 40) {
            eq(status, UserStatus.ACTIVE)
            ge(createdAt, 0L)
            like(name, "Ada%")
            orderBy(createdAt, descending = true)
        }
        respond()
        val typed = session.query(users) {
            where {
                status eq UserStatus.ACTIVE
                createdAt ge 0L
                name like "Ada%"
            }
            orderBy(createdAt.desc())
            limit(20)
            offset(40)
        }.list()
        assertEquals(legacy, typed)
        assertEquals(2, session.calls.size)
        assertEquals(session.calls[0], session.calls[1])
        assertEquals(listOf("active", "0", "Ada%", "20", "40"), session.calls[1].second)
        assertContains(session.calls[1].first, """WHERE "removed" = FALSE AND "status" = $1 AND "created_at" >= $2 """)
        assertContains(session.calls[1].first, """ORDER BY "created_at" DESC, "id" LIMIT $4 OFFSET $5""")
    }

    @Test
    fun defaultsToFiftyRowsPrimaryKeyOrderAndCombinesWhereBlocks() = runTest {
        respond()
        session.query(users) {
            where { age gt 1 }
            where { name like "A%" }
        }.list()
        val (sql, params) = session.calls.single()
        assertEquals(
            """SELECT "id", "status", "age", "name", "nickname", "created_at", "removed" FROM "users" """ +
                """WHERE "removed" = FALSE AND "age" > $1 AND "name" LIKE $2 ORDER BY "id" LIMIT $3 OFFSET $4""",
            sql,
        )
        assertEquals(listOf("1", "A%", "50", "0"), params)
    }

    @Test
    fun preservesNullListAndNestedGroupSemantics() = runTest {
        respond()
        session.query(users) {
            where {
                nickname eq null
                age ne null
                or {
                    name like "A%"
                    and {
                        age lt 30
                        age ge 18
                    }
                }
            }
        }.list()
        val (sql, params) = session.calls.single()
        assertEquals(
            """SELECT "id", "status", "age", "name", "nickname", "created_at", "removed" FROM "users" """ +
                """WHERE "removed" = FALSE AND "nickname" IS NULL AND "age" IS NOT NULL """ +
                """AND ("name" LIKE $1 OR ("age" < $2 AND "age" >= $3)) ORDER BY "id" LIMIT $4 OFFSET $5""",
            sql,
        )
        assertEquals(listOf("A%", "30", "18", "50", "0"), params)

        respond()
        session.calls.clear()
        session.query(users) {
            where { nickname inList emptyList() }
        }.list()
        val (emptySql, emptyParams) = session.calls.single()
        assertContains(emptySql, """WHERE "removed" = FALSE AND FALSE ORDER BY "id""")
        assertEquals(listOf("50", "0"), emptyParams)
    }

    @Test
    fun pageUsesLimitAsSizeAndTheBuilderCanBeReused() = runTest {
        val row = listOf("7", "ACTIVE", "20", "Ada", null, "100", "f")
        session.onFetch = { _, _ ->
            SqlResult(
                listOf("id", "status", "age", "name", "nickname", "created_at", "removed"),
                listOf(row, listOf("8", "ACTIVE", "21", "Bob", null, "101", "f")),
            )
        }
        val query = session.query(users) {
            where { age gte 18 }
            orderBy(id.asc())
            limit(1)
            offset(5)
        }
        val page = query.page()
        assertEquals(listOf(7L to "Ada"), page.items)
        assertEquals(6L, page.nextOffset)
        val first = session.calls.single()
        assertEquals(
            """SELECT "id", "status", "age", "name", "nickname", "created_at", "removed" FROM "users" """ +
                """WHERE "removed" = FALSE AND "age" >= $1 ORDER BY "id" ASC LIMIT $2 OFFSET $3""",
            first.first,
        )
        assertEquals(listOf("18", "2", "5"), first.second)

        session.calls.clear()
        respond()
        assertEquals(listOf(7L to "Ada"), query.list())
        val second = session.calls.single()
        assertEquals(first.first, second.first)
        assertEquals(listOf("18", "1", "5"), second.second)
    }

    @Test
    fun rejectsInvalidDslInputsBeforeFetch() = runTest {
        respond()
        session.query(users) {
            where { nickname inList emptyList() }
        }.list()
        assertEquals(1, session.calls.size)

        val foreign = Column<Long>("foreign_id", SqlParameter::long)
        assertFailsWith<IllegalArgumentException> {
            session.query(users) { where { nickname inList List(1001) { it.toString() } } }.list()
        }
        assertFailsWith<IllegalArgumentException> { session.query(users) { where { or { } } }.list() }
        assertFailsWith<IllegalArgumentException> { session.query(users) { where { foreign eq 1L } }.list() }
        assertFailsWith<IllegalArgumentException> {
            session.query(users) {
                where { age gte 1 }
                limit(0)
            }.list()
        }
        assertFailsWith<IllegalArgumentException> { session.query(users) { offset(-1) }.list() }
        assertFailsWith<IllegalArgumentException> { session.query(users) { orderBy(id.asc(), id.desc()) }.list() }
        assertEquals(1, session.calls.size)
    }

    @Test
    fun supportsRemainingComparisonOperatorsAndNullableTextLike() = runTest {
        respond()
        session.query(users) {
            where {
                nickname like "A%"
                nickname.isNotNull()
                age ne 5
                age lt 40
                age le 41
                age lte 42
                createdAt le 1000L
            }
            orderBy(id)
        }.list()
        val (sql, params) = session.calls.single()
        assertEquals(
            """SELECT "id", "status", "age", "name", "nickname", "created_at", "removed" FROM "users" """ +
                """WHERE "removed" = FALSE AND "nickname" LIKE $1 AND "nickname" IS NOT NULL AND "age" <> $2 """ +
                """AND "age" < $3 AND "age" <= $4 AND "age" <= $5 AND "created_at" <= $6 """ +
                """ORDER BY "id" ASC LIMIT $7 OFFSET $8""",
            sql,
        )
        assertEquals(listOf("A%", "5", "40", "41", "42", "1000", "50", "0"), params)
    }

    @Test
    fun ordersProjectedAggregatesWithSortOrderAndKeepsGroupingRules() = runTest {
        val total = countOf(id)
        val query = session.repository(users).select(name, total) { this[name] to this[total] }
        session.onFetch = { _, _ -> SqlResult(listOf("p0", "p1"), listOf(listOf("Ada", "3"))) }
        val rows = query.query {
            where { name like "A%" }
            orderBy(total.desc())
            limit(10)
        }.list()
        assertEquals(listOf("Ada" to 3L), rows)
        val (sql, params) = session.calls.single()
        assertContains(
            sql,
            """WHERE "removed" = FALSE AND "name" LIKE $1 GROUP BY "name" ORDER BY p1 DESC, "name" LIMIT $2 OFFSET $3""",
        )
        assertEquals(listOf("A%", "10", "0"), params)
        assertFailsWith<IllegalArgumentException> { query.query { orderBy(countOf(id).desc()) }.list() }
    }

    @Test
    fun tableWithoutSoftDeleteKeepsStablePrimaryKeyOrder() = runTest {
        val plainId = Column<Long>("id", SqlParameter::long)
        val label = Column<String>("label", SqlParameter::text)
        val plain = SqlTable("plain", plainId, listOf(plainId, label), setOf(label)) { long("id") to text("label") }
        session.onFetch = { _, _ -> SqlResult(listOf("id", "label"), listOf(listOf("1", "a"))) }
        val rows = session.query(plain) {
            where { label eq "a" }
            orderBy(label.asc())
        }.list()
        assertEquals(listOf(1L to "a"), rows)
        val (sql, params) = session.calls.single()
        assertEquals(
            """SELECT "id", "label" FROM "plain" WHERE "label" = $1 ORDER BY "label" ASC, "id" LIMIT $2 OFFSET $3""",
            sql,
        )
        assertEquals(listOf("a", "50", "0"), params)
    }
}
