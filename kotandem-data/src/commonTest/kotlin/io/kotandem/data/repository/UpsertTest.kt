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
 * Class Name: UpsertTest
 * Description: 验证批量 upsert 的参数化、更新白名单、托管列、版本拒绝、逻辑删除与行列限额。
 */
class UpsertTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val label = Column<String?>("label", SqlParameter::text)
    private val note = Column<String?>("note", SqlParameter::text)
    private val updatedAt = Column<Long>("updated_at", SqlParameter::long)
    private val items = SqlTable(
        "items",
        id,
        listOf(id, label, note, updatedAt),
        setOf(label, note),
        ManagedColumns(updatedAt = updatedAt),
    ) { long("id") to textOrNull("label") }
    private val session = RecordingSession()
    private val records = session.repository(items)

    @Test
    fun upsertAllBindsRowsAndUpdatesOnlyWhitelistedColumns() = runTest {
        val rows = listOf(1L to "Ada", 2L to "O'Connor'; DROP TABLE items; --")
        session.onFetch = { _, _ ->
            SqlResult(listOf("upserted"), listOf(listOf("1"), listOf("1")))
        }
        val count = records.upsertAll(rows, { it.first }, listOf(id), setOf(label)) { set(label, it.second) }
        assertEquals(2, count)
        val (sql, params) = session.calls.single()
        assertEquals(
            """INSERT INTO "items" ("id", "label", "updated_at") VALUES ($1, $2, floor(extract(epoch from """ +
                """statement_timestamp()) * 1000)::bigint), ($3, $4, floor(extract(epoch from statement_timestamp()) """ +
                """* 1000)::bigint) ON CONFLICT ("id") DO UPDATE SET "label" = EXCLUDED."label", "updated_at" = """ +
                """floor(extract(epoch from statement_timestamp()) * 1000)::bigint RETURNING 1 AS upserted""",
            sql,
        )
        assertEquals(listOf("1", "Ada", "2", "O'Connor'; DROP TABLE items; --"), params)
        assertFalse("O'Connor" in sql)
        assertFalse("DROP TABLE" in sql)
        assertFalse("note" in sql)
    }

    @Test
    fun rejectsVersionedTablesAndInvalidWhitelistsBeforeSendingSql() = runTest {
        val version = Column<Long>("revision", SqlParameter::long)
        val versioned = SqlTable(
            "versioned",
            id,
            listOf(id, label, version),
            setOf(label),
            ManagedColumns(version = version),
        ) { long("id") to textOrNull("label") }
        assertFailsWith<IllegalArgumentException> {
            session.repository(versioned).upsertAll(listOf(1L to "a"), { it.first }, listOf(id), setOf(label)) {
                set(label, it.second)
            }
        }
        val foreign = Column<Long>("foreign_id", SqlParameter::long)
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(emptyList<Pair<Long, String>>(), { it.first }, listOf(id), emptySet()) { }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, listOf(id), setOf(updatedAt)) { set(label, it.second) }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, listOf(id), setOf(id)) { set(label, it.second) }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, listOf(id), setOf(note)) { set(label, it.second) }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, emptyList(), setOf(label)) { set(label, it.second) }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, listOf(label, label), setOf(label)) {
                set(label, it.second)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, listOf(foreign), setOf(label)) {
                set(label, it.second)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a"), { it.first }, listOf(id), setOf(label)) { }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a", 1L to "b"), { it.first }, listOf(id), setOf(label)) {
                set(label, it.second)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(listOf(1L to "a", 2L to "b"), { it.first }, listOf(id), setOf(label)) { row ->
                if (row.first == 1L) set(label, row.second)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(List(1001) { it.toLong() to "x" }, { it.first }, listOf(id), setOf(label)) {
                set(label, it.second)
            }
        }
        assertEquals(0, session.calls.size)
        assertEquals(
            0,
            records.upsertAll(emptyList<Pair<Long, String>>(), { it.first }, listOf(id), setOf(label)) { },
        )
        assertEquals(0, session.calls.size)
    }

    @Test
    fun softDeleteFiltersConflictUpdatesAndManagedColumnsStayInternal() = runTest {
        val removed = Column<Boolean>("removed", SqlParameter::boolean)
        val soft = SqlTable(
            "notes",
            id,
            listOf(id, label, removed, updatedAt),
            setOf(label),
            ManagedColumns(deleted = removed, updatedAt = updatedAt),
        ) { long("id") to textOrNull("label") }
        session.onFetch = { _, _ -> SqlResult(listOf("upserted"), listOf(listOf("1"))) }
        val count = session.repository(soft).upsertAll(
            listOf(7L to "v"),
            { it.first },
            listOf(id),
            setOf(label),
        ) { set(label, it.second) }
        assertEquals(1, count)
        val (sql, params) = session.calls.single()
        assertEquals(
            """INSERT INTO "notes" ("id", "label", "removed", "updated_at") VALUES ($1, $2, FALSE, """ +
                """floor(extract(epoch from statement_timestamp()) * 1000)::bigint) ON CONFLICT ("id") DO UPDATE """ +
                """SET "label" = EXCLUDED."label", "updated_at" = floor(extract(epoch from statement_timestamp()) """ +
                """* 1000)::bigint WHERE "notes"."removed" = FALSE RETURNING 1 AS upserted""",
            sql,
        )
        assertEquals(listOf("7", "v"), params)
    }

    @Test
    fun conflictKeyAndUpdateWhitelistAreExplicit() = runTest {
        session.onFetch = { _, _ -> SqlResult(listOf("upserted"), emptyList()) }
        val count = records.upsertAll(
            listOf(Triple(1L, "a", "n")),
            { it.first },
            conflictOn = listOf(note),
            update = setOf(label),
        ) { row ->
            set(label, row.second)
            set(note, row.third)
        }
        assertEquals(0, count)
        val (sql, params) = session.calls.single()
        assertContains(sql, """INSERT INTO "items" ("id", "label", "note", "updated_at") VALUES ($1, $2, $3,""")
        assertContains(sql, """ON CONFLICT ("note") DO UPDATE SET "label" = EXCLUDED."label", "updated_at" =""")
        assertFalse("\"note\" = EXCLUDED" in sql)
        assertEquals(listOf("1", "a", "n"), params)
    }

    @Test
    fun enforcesRowAndParameterBoundsAtTheirLimits() = runTest {
        val wideId = Column<Long>("id", SqlParameter::long)
        val columns64 = List(64) { Column<Int>("c$it", SqlParameter::int) }
        val wide64 = SqlTable("wide64", wideId, listOf(wideId) + columns64, columns64.toSet()) { long("id") }
        session.onFetch = { _, params ->
            SqlResult(listOf("upserted"), List(params.size / 65) { listOf("1") })
        }
        val rows = List(1000) { it.toLong() }
        val count = session.repository(wide64).upsertAll(rows, { it }, listOf(wideId), columns64.toSet()) { row ->
            columns64.forEachIndexed { index, column -> set(column, row.toInt() + index) }
        }
        assertEquals(1000, count)
        assertEquals(65000, session.calls.single().second.size)
        assertContains(session.calls.single().first, """ON CONFLICT ("id") DO UPDATE SET "c0" = EXCLUDED."c0"""")

        val columns65 = List(65) { Column<Int>("w$it", SqlParameter::int) }
        val wide65 = SqlTable("wide65", wideId, listOf(wideId) + columns65, columns65.toSet()) { long("id") }
        assertFailsWith<IllegalArgumentException> {
            session.repository(wide65).upsertAll(rows, { it }, listOf(wideId), columns65.toSet()) { row ->
                columns65.forEachIndexed { index, column -> set(column, row.toInt() + index) }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            records.upsertAll(List(1001) { it.toLong() to "x" }, { it.first }, listOf(id), setOf(label)) {
                set(label, it.second)
            }
        }
        assertEquals(1, session.calls.size)
    }
}
