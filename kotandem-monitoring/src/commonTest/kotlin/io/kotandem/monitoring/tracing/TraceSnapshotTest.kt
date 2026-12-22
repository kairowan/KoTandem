package io.kotandem.monitoring.tracing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: TraceSnapshotTest
 * Description: 验证追踪快照按 traceId 聚合以及有界环形淘汰和 dropped 累计。
 */
class TraceSnapshotTest {
    @Test
    fun groupsSpansByTraceIdKeepingCompletionOrder() {
        val first = span("trace-a")
        val other = span("trace-b")
        val second = span("trace-a", kind = TraceSpanKind.SUBSCRIPTION, durationMillis = 7)
        val snapshot = TraceSnapshot(listOf(first, other, second))

        val grouped = snapshot.byTraceId()
        assertEquals(listOf(first, second), grouped["trace-a"])
        assertEquals(listOf(other), grouped["trace-b"])
        assertEquals(listOf("trace-a", "trace-b"), grouped.keys.toList())
    }

    @Test
    fun appendSpanKeepsOnlyRecentEntriesWithinCapacity() {
        var snapshot = TraceSnapshot()
        for (index in 0 until 5) {
            snapshot = snapshot.appendSpan(span("trace-$index"), capacity = 3)
        }
        assertEquals(listOf("trace-2", "trace-3", "trace-4"), snapshot.spans.map { it.traceId })
        assertEquals(2L, snapshot.dropped)

        val belowCapacity = TraceSnapshot()
            .appendSpan(span("trace-x"), capacity = 3)
            .appendSpan(span("trace-y"), capacity = 3)
        assertEquals(2, belowCapacity.spans.size)
        assertEquals(0L, belowCapacity.dropped)
        assertFailsWith<IllegalArgumentException> {
            TraceSnapshot().appendSpan(span("trace-z"), capacity = 0)
        }
    }

    @Test
    fun traceSpanNewFieldsDefaultForExistingConstructorsAndDeriveError() {
        val legacy = TraceSpan(
            traceId = "trace-a",
            requestId = null,
            kind = TraceSpanKind.RPC,
            status = 200,
            durationMillis = 5,
            procedure = "user.get",
        )
        assertNull(legacy.startTimeUnixNano)
        assertNull(legacy.endTimeUnixNano)
        assertNull(legacy.spanId)
        assertNull(legacy.parentSpanId)
        assertFalse(legacy.isError)

        val serverError = TraceSpan("trace-b", null, TraceSpanKind.RPC, 503, 5, "user.get")
        assertTrue(serverError.isError)
        assertEquals(503, serverError.status)
        assertEquals("user.get", serverError.procedure)
    }

    private fun span(
        traceId: String,
        kind: TraceSpanKind = TraceSpanKind.RPC,
        durationMillis: Long = 1,
    ): TraceSpan = TraceSpan(
        traceId = traceId,
        requestId = null,
        kind = kind,
        status = 200,
        durationMillis = durationMillis,
        procedure = if (kind == TraceSpanKind.RPC) "user.get" else null,
    )
}
