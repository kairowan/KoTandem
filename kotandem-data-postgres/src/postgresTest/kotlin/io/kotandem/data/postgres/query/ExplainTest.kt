package io.kotandem.data.postgres.query

import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.SqlSession
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ExplainTest
 * Description: 在隔离的 PostgreSQL 中验证只读 EXPLAIN 的参数绑定、脱敏字段、事务归属、期限和取消。
 */
@OptIn(ExperimentalForeignApi::class)
class ExplainTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())

    private suspend fun Database.createNotes(schema: String) {
        transaction {
            query("DROP SCHEMA IF EXISTS $schema CASCADE")
            query("CREATE SCHEMA $schema")
            query("CREATE TABLE $schema.notes (id bigint PRIMARY KEY, title text NOT NULL, note text)")
            query(
                "INSERT INTO $schema.notes VALUES (1, 'first', 'private_explain_value'), (2, 'second', NULL)"
            )
        }
    }

    private fun QueryPlan.visibleText(): String = buildString {
        for (node in nodes) {
            append(node.nodeType).append('|').append(node.startupCost).append('|')
            append(node.totalCost).append('|').append(node.planRows).append('|')
            append(node.actualStartupMillis).append('|').append(node.actualTotalMillis).append('|')
            append(node.actualRows).append('|').append(node.actualLoops).append('|')
            node.buffers?.let {
                append(it.sharedHitBlocks).append('|').append(it.sharedReadBlocks).append('|')
                append(it.sharedDirtiedBlocks).append('|').append(it.sharedWrittenBlocks).append('|')
                append(it.localHitBlocks).append('|').append(it.localReadBlocks).append('|')
                append(it.tempReadBlocks).append('|').append(it.tempWrittenBlocks)
            }
        }
        append(planningMillis).append('|').append(executionMillis).append('|').append(analyzed)
    }

    @Test
    fun explainsParameterizedQueryWithSafeFieldsOnly(): Unit = runBlocking {
        val db = postgres(info)
        try {
            db.createNotes("explain_check")
            val plain = db.explain(
                "SELECT id, title FROM explain_check.notes WHERE id = $1",
                SqlParameter.long(1),
            )
            assertFalse(plain.analyzed)
            assertTrue(plain.nodes.isNotEmpty())
            assertTrue(plain.nodes.any { it.nodeType.contains("Scan") })
            assertTrue(plain.nodes.first().totalCost != null)
            assertTrue(plain.nodes.all { it.actualTotalMillis == null && it.buffers == null })
            assertNull(plain.executionMillis)

            val analyzed = db.explain(
                "SELECT id, title FROM explain_check.notes WHERE title = $1",
                SqlParameter.text("first"),
                analyze = true,
            )
            assertTrue(analyzed.analyzed)
            assertTrue(analyzed.nodes.any { it.actualTotalMillis != null && it.actualRows != null })
            assertTrue(analyzed.nodes.any { it.buffers != null })
            assertTrue(analyzed.executionMillis != null)
            for (hidden in listOf("private_explain_value", "explain_check", "SELECT", "$1")) {
                assertFalse(analyzed.visibleText().contains(hidden), "EXPLAIN result leaked $hidden")
            }

            val withoutBuffers = db.explain(
                "SELECT id FROM explain_check.notes WHERE id = $1",
                SqlParameter.long(1),
                analyze = true,
                buffers = false,
            )
            assertTrue(withoutBuffers.analyzed)
            assertTrue(withoutBuffers.nodes.all { it.buffers == null })

            val trailingSemicolon = db.explain("SELECT 1;")
            assertTrue(trailingSemicolon.nodes.single().nodeType.isNotBlank())
        } finally {
            db.close()
        }
    }

    @Test
    fun enforcesReadOnlyQueryAndItsOwnTransaction(): Unit = runBlocking {
        val db = postgres(info)
        try {
            db.createNotes("explain_owner")
            for (rejected in listOf(
                "DELETE FROM explain_owner.notes",
                "INSERT INTO explain_owner.notes VALUES (3, 'third', NULL)",
                "UPDATE explain_owner.notes SET title = 'changed'",
                "DROP TABLE explain_owner.notes",
                "CREATE TABLE explain_owner.other (id bigint)",
                "EXPLAIN SELECT 1",
                "SELECT 1; SELECT 2",
            )) {
                assertFailsWith<IllegalArgumentException>("Expected rejection for $rejected") {
                    db.explain(rejected, analyze = true)
                }
            }
            db.transaction {
                query("SELECT 1")
                val plan = db.explain(
                    "SELECT id FROM explain_owner.notes WHERE id = $1",
                    SqlParameter.long(1),
                    analyze = true,
                )
                assertTrue(plan.nodes.isNotEmpty())
                assertFailsWith<IllegalStateException> {
                    db.explain(
                        "WITH gone AS (DELETE FROM explain_owner.notes WHERE id = 1 RETURNING id) SELECT * FROM gone",
                        analyze = true,
                    )
                }
                assertEquals("2", query("SELECT count(*) FROM explain_owner.notes").single().single())
                assertEquals("1", query("SELECT 1").single().single())
            }
            assertEquals("2", db.transaction {
                query("SELECT count(*) FROM explain_owner.notes").single().single()
            })
        } finally {
            db.close()
        }
    }

    @Test
    fun enforcesSizeNodeTimeoutAndCancellationLimits(): Unit = runBlocking {
        val db = postgres(info)
        try {
            assertFailsWith<IllegalArgumentException> { db.explain("SELECT 1", timeoutMillis = 0) }
            assertFailsWith<IllegalArgumentException> { db.explain("SELECT 1", maxPlanBytes = 0) }
            val sized = assertFailsWith<IllegalStateException> { db.explain("SELECT 1", maxPlanBytes = 8) }
            assertEquals("EXPLAIN result exceeds size limit", sized.message)
            val limited = assertFailsWith<IllegalStateException> {
                db.explain("SELECT * FROM pg_catalog.generate_series(1, 10) ORDER BY 1", maxPlanNodes = 1)
            }
            assertEquals("EXPLAIN result exceeds node limit", limited.message)
            assertFailsWith<TransactionTimeout> {
                db.explain("SELECT pg_sleep(2)", analyze = true, timeoutMillis = 100)
            }
            val cancelled = withTimeoutOrNull(250) {
                db.explain("SELECT pg_sleep(5)", analyze = true, timeoutMillis = 5_000)
            }
            assertNull(cancelled)
            assertEquals("1", db.transaction { query("SELECT 1").single().single() })
        } finally {
            db.close()
        }
    }
}
