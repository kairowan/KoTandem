package io.kotandem.data.postgres.query

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ExplainPlanTest
 * Description: 验证脱敏执行计划解析只复制白名单字段并拒绝超限、损坏或非 JSON 的服务器输出。
 */
class ExplainPlanTest {
    private val json = """
        [
          {
            "Plan": {
              "Node Type": "Nested Loop",
              "Startup Cost": 1.5,
              "Total Cost": 10.25,
              "Plan Rows": 3,
              "Plan Width": 99,
              "Actual Startup Time": 0.05,
              "Actual Total Time": 0.2,
              "Actual Rows": 2,
              "Actual Loops": 1,
              "Shared Hit Blocks": 5,
              "Shared Read Blocks": 2,
              "Filter": "private_explain_value = secret",
              "Relation Name": "private_table",
              "Plans": [
                {
                  "Node Type": "Seq Scan",
                  "Startup Cost": 0,
                  "Total Cost": 1,
                  "Plan Rows": 10,
                  "Relation Name": "private_table",
                  "Alias": "private_alias"
                },
                {
                  "Node Type": "Index Scan",
                  "Startup Cost": 0,
                  "Total Cost": 2,
                  "Plan Rows": 1,
                  "Output": ["secret_column"]
                }
              ]
            },
            "Planning Time": 0.123,
            "Execution Time": 0.456
          }
        ]
    """.trimIndent()

    @Test
    fun copiesOnlyWhitelistedPlanFields() {
        val plan = parseExplainPlan(json, analyzed = true)
        assertTrue(plan.analyzed)
        assertEquals(0.123, plan.planningMillis)
        assertEquals(0.456, plan.executionMillis)
        assertEquals(listOf("Nested Loop", "Seq Scan", "Index Scan"), plan.nodes.map { it.nodeType })
        assertEquals(listOf(0, 1, 1), plan.nodes.map { it.depth })
        val root = plan.nodes.first()
        assertEquals(1.5, root.startupCost)
        assertEquals(10.25, root.totalCost)
        assertEquals(3.0, root.planRows)
        assertEquals(0.05, root.actualStartupMillis)
        assertEquals(0.2, root.actualTotalMillis)
        assertEquals(2.0, root.actualRows)
        assertEquals(1.0, root.actualLoops)
        assertEquals(5, root.buffers?.sharedHitBlocks)
        assertEquals(2, root.buffers?.sharedReadBlocks)
        assertEquals(0, root.buffers?.tempWrittenBlocks)
        assertNull(plan.nodes[1].actualTotalMillis)
        assertNull(plan.nodes[1].buffers)

        val visibleText = buildString {
            for (node in plan.nodes) {
                append(node.nodeType).append('|').append(node.startupCost).append('|')
                append(node.totalCost).append('|').append(node.planRows).append('|')
                append(node.actualStartupMillis).append('|').append(node.actualTotalMillis).append('|')
                append(node.actualRows).append('|').append(node.actualLoops).append('|')
                node.buffers?.let { append(it.sharedHitBlocks).append(it.sharedReadBlocks) }
            }
            append(plan.planningMillis).append(plan.executionMillis).append(plan.analyzed)
        }
        for (hidden in listOf("private_explain_value", "secret", "private_table", "private_alias", "secret_column", "SELECT")) {
            assertFalse(visibleText.contains(hidden), "EXPLAIN result leaked $hidden")
        }
    }

    @Test
    fun unanalyzedPlanHasNoActualFields() {
        val unanalyzedJson = json.replace(
            "\"Actual Startup Time\": 0.05,", "",
        ).replace(
            "\"Actual Total Time\": 0.2,", "",
        ).replace(
            "\"Actual Rows\": 2,", "",
        ).replace(
            "\"Actual Loops\": 1,", "",
        ).replace(
            "\"Shared Hit Blocks\": 5,", "",
        ).replace(
            "\"Shared Read Blocks\": 2,", "",
        ).replace(
            "\"Execution Time\": 0.456", "\"Unused\": 0",
        )
        val plan = parseExplainPlan(unanalyzedJson, analyzed = false)
        assertFalse(plan.analyzed)
        assertNull(plan.executionMillis)
        assertNull(plan.nodes.first().actualTotalMillis)
        assertNull(plan.nodes.first().buffers)
    }

    @Test
    fun rejectsOversizedOrMalformedOutputWithoutEchoingIt() {
        val sized = assertFailsWith<IllegalStateException> {
            parseExplainPlan(json, analyzed = true, maxPlanBytes = 32)
        }
        assertEquals("EXPLAIN result exceeds size limit", sized.message)
        val limited = assertFailsWith<IllegalStateException> {
            parseExplainPlan(json, analyzed = true, maxPlanNodes = 2)
        }
        assertEquals("EXPLAIN result exceeds node limit", limited.message)
        val malformed = assertFailsWith<IllegalStateException> {
            parseExplainPlan("[{\"Plan\": {\"Node Type\": \"secret_plan\"", analyzed = true)
        }
        assertEquals("Invalid EXPLAIN JSON", malformed.message)
    }
}
