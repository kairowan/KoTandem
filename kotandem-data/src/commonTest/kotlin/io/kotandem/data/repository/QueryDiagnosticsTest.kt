package io.kotandem.data.repository

import io.kotandem.core.logging.SqlOperation
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: QueryDiagnosticsTest
 * Description: 验证事务内查询模式计数、快照隔离以及指纹不保留 SQL 原文或参数值。
 */
class QueryDiagnosticsTest {
    private val id = Column<Long>("id", SqlParameter::long)
    private val label = Column<String?>("label", SqlParameter::text)
    private val items = SqlTable("items", id, listOf(id, label), setOf(label)) { long("id") to textOrNull("label") }
    private val session = RecordingSession()

    @Test
    fun countsRepeatedPrimaryKeyQueriesByPatternWithoutKeepingValues() = runTest {
        session.onFetch = { _, params ->
            val columns = listOf("id", "label")
            if (params.single() == "3") {
                SqlResult(columns, emptyList())
            } else {
                SqlResult(columns, listOf(listOf(params.single(), "v")))
            }
        }
        val diagnostics = QueryDiagnostics(session)
        val repository = diagnostics.repository(items)
        assertEquals(1L to "v", repository.findById(1L))
        assertEquals(2L to "v", repository.findById(2L))
        assertNull(repository.findById(3L))
        val snapshot = diagnostics.snapshot()
        assertEquals(3, snapshot.total)
        assertEquals(1, snapshot.patterns.size)
        val pattern = snapshot.patterns.keys.single()
        assertEquals(SqlOperation.SELECT, pattern.operation)
        assertEquals(3L, snapshot.count(pattern))
        assertTrue(Regex("[0-9a-f]{16}").matches(pattern.fingerprint))
        assertFalse("SELECT" in pattern.fingerprint)
        assertFalse("items" in snapshot.toString())
        assertNull(snapshot.patterns[QueryPattern(SqlOperation.INSERT, pattern.fingerprint)])
    }

    @Test
    fun forwardsTextQueriesAndNormalizesLiteralsKeywordsAndPlaceholders() = runTest {
        session.onQuery = { _, params -> listOf(listOf("ok-${params.firstOrNull()}")) }
        val diagnostics = QueryDiagnostics(session)
        assertEquals(
            listOf(listOf("ok-42")),
            diagnostics.query("SELECT name FROM users WHERE name = 'Ada' AND id = $1", "42"),
        )
        assertEquals(
            listOf(listOf("ok-43")),
            diagnostics.query("select name from users where name = 'O''Brien' and id = $1", "43"),
        )
        val snapshot = diagnostics.snapshot()
        assertEquals(2, snapshot.total)
        assertEquals(1, snapshot.patterns.size)
        val pattern = snapshot.patterns.keys.single()
        assertEquals(SqlOperation.SELECT, pattern.operation)
        assertEquals(2L, snapshot.count(pattern))
        assertEquals(listOf(listOf("42"), listOf("43")), session.calls.map { it.second })
        assertFalse("Ada" in pattern.fingerprint)
        assertFalse("users" in pattern.fingerprint)
    }

    @Test
    fun snapshotsAreIndependentAndChunkedBatchesShareOnePattern() = runTest {
        session.onFetch = { _, params -> SqlResult(listOf("id", "label"), params.map { listOf(it, "v") }) }
        val diagnostics = QueryDiagnostics(session)
        val repository = diagnostics.repository(items)
        val rows = repository.findByIds((1L..1001L).toList()) { it.first }
        assertEquals(1001, rows.size)
        val before = diagnostics.snapshot()
        assertEquals(2, before.total)
        assertEquals(1, before.patterns.size)
        assertEquals(2L, before.patterns.values.single())

        session.onQuery = { _, _ -> emptyList() }
        diagnostics.query("DELETE FROM scratch WHERE id = $1", "1")
        val after = diagnostics.snapshot()
        assertEquals(2, before.total)
        assertEquals(1, before.patterns.size)
        assertEquals(3, after.total)
        assertEquals(2, after.patterns.size)
        assertEquals(SqlOperation.DELETE, after.patterns.keys.last().operation)
    }

    @Test
    fun longBindingListsCollapseWithoutRecursingOrMergingNonBindings() = runTest {
        session.onQuery = { _, _ -> emptyList() }
        val diagnostics = QueryDiagnostics(session)
        val bindings = List(20_000) { "?" }.joinToString(" ,\n ")
        diagnostics.query("SELECT * FROM items WHERE id IN ($bindings)")
        diagnostics.query("SELECT * FROM items WHERE id IN ($1, 2, 'three')")
        diagnostics.query("SELECT * FROM items WHERE id IN (?)")
        diagnostics.query("SELECT * FROM items WHERE id IN (?, label, ?)")
        assertEquals(listOf(3L, 1L), diagnostics.snapshot().patterns.values.toList())
    }

    @Test
    fun failedCallsAreCountedOnceBeforeDelegation() = runTest {
        session.onQuery = { _, _ -> error("driver failure") }
        val diagnostics = QueryDiagnostics(session)
        assertFailsWith<IllegalStateException> {
            diagnostics.query("UPDATE scratch SET value = $1 WHERE id = $2", "a", "b")
        }
        val snapshot = diagnostics.snapshot()
        assertEquals(1, snapshot.total)
        val pattern = snapshot.patterns.keys.single()
        assertEquals(SqlOperation.UPDATE, pattern.operation)
        assertEquals(1L, snapshot.count(pattern))
    }

    @Test
    fun reportsRepeatedSelectPatternsAsThresholdSuggestions() = runTest {
        session.onFetch = { _, params ->
            SqlResult(listOf("id", "label"), listOf(listOf(params.single(), "v")))
        }
        val diagnostics = QueryDiagnostics(session)
        val repository = diagnostics.repository(items)
        repeat(7) { repository.findById((it + 1).toLong()) }
        session.onQuery = { _, _ -> emptyList() }
        repeat(9) { diagnostics.query("UPDATE scratch SET value = $1 WHERE id = $2", "a", "b") }

        val snapshot = diagnostics.snapshot()
        val pattern = snapshot.patterns.keys.single { it.operation == SqlOperation.SELECT }
        val suggestion = snapshot.suggestions().single()
        assertEquals(pattern, suggestion.pattern)
        assertEquals(7L, suggestion.count)
        assertEquals(listOf(suggestion), diagnostics.suggestions())
        assertTrue(snapshot.suggestions(threshold = 8).isEmpty())
        assertEquals(1, snapshot.suggestions(threshold = 7).size)
        assertEquals(16, diagnostics.snapshot().total)
        assertEquals(2, diagnostics.snapshot().patterns.size)
    }

    @Test
    fun suggestionsSortByCountAndRejectNonPositiveThresholds() = runTest {
        session.onQuery = { _, _ -> emptyList() }
        val diagnostics = QueryDiagnostics(session)
        repeat(6) { diagnostics.query("SELECT a FROM t WHERE id = $1", "1") }
        repeat(8) { diagnostics.query("SELECT b FROM s WHERE id = $1", "1") }
        val suggestions = diagnostics.suggestions(threshold = 2)
        assertEquals(listOf(8L, 6L), suggestions.map { it.count })
        assertTrue(suggestions.all { it.pattern.operation == SqlOperation.SELECT })
        assertTrue(suggestions.none { "SELECT" in it.pattern.fingerprint })
        assertFailsWith<IllegalArgumentException> { diagnostics.suggestions(threshold = 0) }
        assertFailsWith<IllegalArgumentException> { diagnostics.snapshot().suggestions(threshold = -1) }
        assertEquals(14, diagnostics.snapshot().total)
    }
}
