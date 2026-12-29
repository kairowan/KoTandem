package io.kotandem.monitoring.lifecycle

import io.kotandem.core.context.RequestContext
import io.kotandem.core.logging.DatabaseOutcome
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.core.logging.SqlCall
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.SqlOperation
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.monitoring.metrics.PrometheusMetrics
import io.kotandem.monitoring.metrics.RpcRouteKey
import io.kotandem.monitoring.tracing.SpanContext
import io.kotandem.monitoring.tracing.TraceSpanKind
import io.kotandem.monitoring.tracing.Traceparent
import io.kotandem.monitoring.tracing.toEpochNanosecondsOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: MonitoringMetricsTest
 * Description: 验证 RPC 直方图累计、有界路由统计、安全追踪快照与并发计数完整性。
 */
class MonitoringMetricsTest {
    @Test
    fun routeLabelsAndSpansKeepTheSameProcedureGrammar() = runBlocking {
        val monitor = Monitoring(this) {}
        val longest = "a." + "b".repeat(126)
        val valid = listOf("a.b", "v1.user.get_2", longest)
        val invalid = listOf("", "a", "a.", "a.b.", ".a.b", "a..b", "a.1", "a._", "A.b", "a.é", longest + "b")
        for (name in valid + invalid + listOf(null)) {
            monitor.record(RpcCompleted(200, 1, traceId = "trace", procedure = name))
            val label = if (name in valid) name else "other"
            assertEquals(label, RpcRouteKey.of(name, 200).procedure)
            assertEquals(if (name == null) null else label, monitor.traceSnapshot().spans.last().procedure)
        }
    }

    @Test
    fun sharedHistogramSplitsOnTheFirstDifferentStatusWithoutChangingEarlierSnapshots() = runBlocking {
        val monitor = Monitoring(this) {}
        val ok = RpcRouteKey("user.get", "2xx")
        repeat(2) { monitor.record(RpcCompleted(200, 7, "req", "trace", "user.get")) }
        val before = monitor.snapshot()
        assertTrue(before.rpcLatency === before.rpcRoutes.getValue(ok))
        monitor.record(RpcCompleted(401, 13, "req", "trace", "user.get"))
        monitor.record(RpcCompleted(200, 3, "req", "trace", "user.get"))
        val after = monitor.snapshot()
        assertEquals(14L, before.rpcLatency.sumMillis)
        assertEquals(17L, after.rpcRoutes.getValue(ok).sumMillis)
        assertEquals(13L, after.rpcRoutes.getValue(RpcRouteKey("user.get", "4xx")).sumMillis)
        assertEquals(30L, after.rpcLatency.sumMillis)
    }

    @Test
    fun accumulatesRpcLatencyAndBoundedRouteStatistics() = runBlocking {
        val monitor = Monitoring(this) {}
        monitor.record(RpcCompleted(200, 10, "req-1", "trace-a", "user.get"))
        monitor.record(RpcCompleted(404, 20, "req-2", "trace-a", "user.get"))
        monitor.record(RpcCompleted(503, 5_000, "req-3", "trace-b", "user.get"))
        monitor.record(RpcCompleted(200, 7, "req-4", "trace-c", null))
        monitor.record(RpcCompleted(200, 7, "req-5", "trace-d", "Bad Route"))

        val snapshot = monitor.snapshot()
        assertEquals(5L, snapshot.calls)
        assertEquals(1L, snapshot.failures)
        assertEquals(5L, snapshot.rpcLatency.count)
        assertEquals(5_044L, snapshot.rpcLatency.sumMillis)
        assertEquals(5_000L, snapshot.rpcLatency.maxMillis)
        assertEquals(0L, snapshot.rpcRouteOverflow)
        assertEquals(4, snapshot.rpcRoutes.size)

        val success = snapshot.rpcRoutes.getValue(RpcRouteKey("user.get", "2xx"))
        assertEquals(1L, success.count)
        assertEquals(10L, success.sumMillis)
        val clientError = snapshot.rpcRoutes.getValue(RpcRouteKey("user.get", "4xx"))
        assertEquals(1L, clientError.count)
        assertEquals(20L, clientError.sumMillis)
        val serverError = snapshot.rpcRoutes.getValue(RpcRouteKey("user.get", "5xx"))
        assertEquals(1L, serverError.count)
        assertEquals(5_000L, serverError.sumMillis)
        val other = snapshot.rpcRoutes.getValue(RpcRouteKey("other", "2xx"))
        assertEquals(2L, other.count)
        assertEquals(14L, other.sumMillis)

        assertEquals(RpcRouteKey("other", "2xx"), RpcRouteKey.of(null, 200))
        assertEquals(RpcRouteKey("other", "2xx"), RpcRouteKey.of("Bad Route", 200))
        assertEquals(RpcRouteKey("user.get", "other"), RpcRouteKey.of("user.get", 99))

        val trace = monitor.traceSnapshot()
        assertEquals(5, trace.spans.size)
        assertEquals("trace-a", trace.spans[0].traceId)
        assertEquals("req-1", trace.spans[0].requestId)
        assertEquals(TraceSpanKind.RPC, trace.spans[0].kind)
        assertEquals("user.get", trace.spans[0].procedure)
        assertEquals(2, trace.byTraceId().getValue("trace-a").size)
        assertNull(trace.spans[3].procedure)
        assertEquals("other", trace.spans[4].procedure)

        val exported = monitor.exportPrometheus()
        assertEquals(PrometheusMetrics.render(snapshot), exported)
        assertTrue("kotandem_rpc_requests_total 5" in exported)
        assertTrue("kotandem_rpc_duration_seconds_sum 5.044" in exported)
        assertTrue(
            "kotandem_rpc_route_requests_total{procedure=\"other\",status_class=\"2xx\"} 2" in exported,
        )
    }

    @Test
    fun capsRouteStatisticsAndCountsOverflow() = runBlocking {
        val monitor = Monitoring(this) {}
        val total = RpcRouteKey.MAX_KEYS + 3
        repeat(total) { index -> monitor.record(RpcCompleted(200, 1, procedure = "route.r$index")) }

        val capped = monitor.snapshot()
        assertEquals(RpcRouteKey.MAX_KEYS, capped.rpcRoutes.size)
        assertEquals(3L, capped.rpcRouteOverflow)
        assertEquals(total.toLong(), capped.calls)
        assertEquals(total.toLong(), capped.rpcLatency.count)
        assertEquals(total.toLong() - capped.rpcRouteOverflow, capped.rpcRoutes.values.sumOf { it.count })

        val existingKey = RpcRouteKey("route.r0", "2xx")
        val before = capped.rpcRoutes.getValue(existingKey).count
        monitor.record(RpcCompleted(200, 1, procedure = "route.r0"))
        val afterExisting = monitor.snapshot()
        assertEquals(before + 1, afterExisting.rpcRoutes.getValue(existingKey).count)
        assertEquals(3L, afterExisting.rpcRouteOverflow)

        monitor.record(RpcCompleted(200, 1, procedure = "route.newkey"))
        val afterNew = monitor.snapshot()
        assertEquals(RpcRouteKey.MAX_KEYS, afterNew.rpcRoutes.size)
        assertEquals(4L, afterNew.rpcRouteOverflow)
        assertEquals(total.toLong() + 2, afterNew.calls)
        assertEquals(total.toLong() + 2, afterNew.rpcLatency.count)
    }

    @Test
    fun capturesOnlySafeTraceIdentifiersInTraceSnapshot() = runBlocking {
        val monitor = Monitoring(this) {}
        monitor.record(RpcCompleted(200, 5, "req-1", "trace-1", "user.get"))
        monitor.record(SubscriptionClosed(200, 50, 4, "req-2", "trace-1"))
        monitor.record(RpcCompleted(200, 6, "req-3", "bad trace", "user.get"))
        monitor.record(RpcCompleted(200, 7, "bad request", "trace-2", "user.get"))
        monitor.record(RpcCompleted(200, 8, null, null, "user.get"))

        assertEquals(4L, monitor.snapshot().calls)
        val snapshot = monitor.traceSnapshot()
        assertEquals(3, snapshot.spans.size)
        assertEquals(0L, snapshot.dropped)
        assertEquals(2, snapshot.byTraceId().getValue("trace-1").size)
        assertEquals(TraceSpanKind.SUBSCRIPTION, snapshot.spans[1].kind)
        assertNull(snapshot.spans[1].procedure)
        assertEquals(50L, snapshot.spans[1].durationMillis)
        assertEquals("trace-2", snapshot.spans[2].traceId)
        assertNull(snapshot.spans[2].requestId)
        assertTrue(snapshot.spans.none { it.traceId == "bad trace" })
    }

    @Test
    fun boundsTraceSnapshotToRecentEntries() = runBlocking {
        val monitor = Monitoring(this) {}
        val total = Monitoring.TRACE_CAPACITY + 2
        repeat(total) { index ->
            monitor.record(RpcCompleted(200, 1, "request-$index", "trace-$index", "user.get"))
        }
        val snapshot = monitor.traceSnapshot()
        assertEquals(Monitoring.TRACE_CAPACITY, snapshot.spans.size)
        assertEquals(2L, snapshot.dropped)
        assertEquals("trace-2", snapshot.spans.first().traceId)
        assertEquals("trace-${total - 1}", snapshot.spans.last().traceId)
    }

    @Test
    fun concurrentRpcRecordsAreCountedWithoutLoss() = runBlocking {
        val workers = 8
        val perWorker = 250
        val query = SqlFinished(SqlCall(SqlOperation.SELECT, 1, null, 0), 20, DatabaseOutcome.SUCCESS, false, false)
        val monitor = Monitoring(this, capacity = 65_536) {}
        withContext(Dispatchers.Default) {
            coroutineScope {
                repeat(workers) { worker ->
                    launch {
                        repeat(perWorker) { index ->
                            monitor.record(PoolChange.OPENED)
                            monitor.record(query)
                            val current = monitor.snapshot()
                            // 每个写入者依次记录建连、SQL、RPC，快照不能把未来的计数拼到旧值上。
                            val db = assertNotNull(current.database)
                            assertTrue(db.pool.opened - current.calls in 1L..workers.toLong())
                            assertTrue(db.statements in (current.calls + 1)..db.pool.opened)
                            monitor.record(
                                RpcCompleted(
                                    status = if (worker < workers / 2) 500 else 200,
                                    durationMillis = 3,
                                    requestId = "request-$worker-$index",
                                    traceId = "trace-$worker-$index",
                                    procedure = "route.r${worker % 4}",
                                ),
                            )
                        }
                    }
                }
            }
        }

        val snapshot = monitor.snapshot()
        assertEquals((workers * perWorker).toLong(), snapshot.calls)
        assertEquals(snapshot.calls, snapshot.database?.pool?.opened)
        assertEquals(snapshot.calls, snapshot.database?.statements)
        assertEquals(((workers / 2) * perWorker).toLong(), snapshot.failures)
        assertEquals(snapshot.calls, snapshot.rpcLatency.count)
        assertEquals(snapshot.calls * 3, snapshot.rpcLatency.sumMillis)
        assertEquals(snapshot.calls, snapshot.rpcRoutes.values.sumOf { it.count })
        assertEquals(0L, snapshot.rpcRouteOverflow)
        assertEquals(8, snapshot.rpcRoutes.size)

        val trace = monitor.traceSnapshot()
        assertEquals(Monitoring.TRACE_CAPACITY, trace.spans.size)
        assertEquals(snapshot.calls - Monitoring.TRACE_CAPACITY, trace.dropped)
        assertEquals(snapshot.calls, trace.sequence)
        assertEquals(Monitoring.TRACE_CAPACITY, trace.spans.map { it.traceId }.toSet().size)
    }

    @Test
    fun recordsSpanTimesSpanIdAndErrorFlag() = runBlocking {
        val monitor = Monitoring(this) {}
        val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
        val before = assertNotNull(Clock.System.now().toEpochNanosecondsOrNull())
        monitor.record(RpcCompleted(200, 25, "req-1", traceId, "user.get"))
        val after = assertNotNull(Clock.System.now().toEpochNanosecondsOrNull())

        val span = monitor.traceSnapshot().spans.single()
        val start = assertNotNull(span.startTimeUnixNano)
        val end = assertNotNull(span.endTimeUnixNano)
        assertEquals(25_000_000L, end - start)
        assertTrue(end in before..after)
        assertTrue(start <= end)
        val spanId = assertNotNull(span.spanId)
        assertTrue(Traceparent.isValidSpanId(spanId))
        assertNull(span.parentSpanId)
        assertFalse(span.isError)

        monitor.record(SubscriptionClosed(503, 40, 2, "req-2", traceId))
        val subscription = monitor.traceSnapshot().spans.last()
        assertEquals(TraceSpanKind.SUBSCRIPTION, subscription.kind)
        assertTrue(subscription.isError)
        val subscriptionSpanId = assertNotNull(subscription.spanId)
        assertNotEquals(spanId, subscriptionSpanId)
        assertEquals(
            40_000_000L,
            assertNotNull(subscription.endTimeUnixNano) - assertNotNull(subscription.startTimeUnixNano),
        )
    }

    @Test
    fun usesMatchingSpanContextAndFallsBackOnMismatch() = runBlocking {
        val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
        val context = RequestContext(requestId = "request-1", traceId = traceId, procedure = "user.get")
        val spanContext = assertNotNull(
            SpanContext.fromRequestContext(
                context,
                "00-$traceId-00f067aa0ba902b7-01",
                Random(4),
            ),
        )
        val monitor = Monitoring(this) {}
        monitor.record(RpcCompleted(200, 10, "request-1", traceId, "user.get"), spanContext)

        val recorded = monitor.traceSnapshot().spans.single()
        assertEquals(spanContext.spanId, recorded.spanId)
        assertEquals(spanContext.parentSpanId, recorded.parentSpanId)
        assertEquals("00f067aa0ba902b7", recorded.parentSpanId)
        assertEquals(traceId, recorded.traceId)

        monitor.record(RpcCompleted(200, 10, "request-2", "trace-2", "user.get"), spanContext)
        val fallback = monitor.traceSnapshot().spans.last()
        assertEquals("trace-2", fallback.traceId)
        assertNotEquals(spanContext.spanId, fallback.spanId)
        assertNotNull(fallback.spanId)
        assertNull(fallback.parentSpanId)
        assertEquals(2L, monitor.snapshot().calls)
    }

    @Test
    fun exportsCurrentSnapshotAsOtlpJson() = runBlocking {
        val monitor = Monitoring(this) {}
        val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
        monitor.record(RpcCompleted(200, 12, "request-1", traceId, "user.get"))
        val span = monitor.traceSnapshot().spans.single()
        val encoded = monitor.exportOtlpJson()
        assertTrue("\"traceId\":\"$traceId\"" in encoded)
        assertTrue("\"spanId\":\"${span.spanId}\"" in encoded)
        assertTrue("\"startTimeUnixNano\":\"${span.startTimeUnixNano}\"" in encoded)
        assertTrue("\"endTimeUnixNano\":\"${span.endTimeUnixNano}\"" in encoded)
        assertFalse("request-1" in encoded)
    }
}
