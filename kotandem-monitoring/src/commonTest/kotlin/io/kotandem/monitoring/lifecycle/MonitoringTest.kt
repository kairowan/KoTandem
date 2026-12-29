package io.kotandem.monitoring.lifecycle

import io.kotandem.core.lifecycle.withPlugins
import io.kotandem.core.logging.CacheEvent
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.core.logging.ServerReady
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.core.logging.SyncEvent
import io.kotandem.monitoring.metrics.LatencyHistogram
import io.kotandem.monitoring.metrics.RpcRouteKey
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Project Name: KoTandem
 * Class Name: MonitoringTest
 * Description: 复核日志字段白名单、容量边界、故障隔离与退出排空。
 */
class MonitoringTest {
    @Test
    fun reusedLogBufferMatchesJsonEncodingForAsciiAndEscapedValues() {
        val line = LogLine()
        val values = (0..127).map { "a${it.toChar()}b" } + listOf("", "v1.user.get", "汉字", "🙂", "a\"\\\nb")
        for (value in values) {
            assertEquals("{\"procedure\":${JsonPrimitive(value)}}", line.encode { put("procedure", value) })
        }
    }

    @Test
    fun decimalFieldsPreserveLimitsAndDoNotRetainDigits() {
        val line = LogLine()
        for (value in listOf(Long.MAX_VALUE, 0L, 10L, 9L, -1L, Long.MIN_VALUE)) {
            assertEquals("{\"n\":$value,\"status\":200}", line.encode { put("n", value); put("status", 200) })
        }
    }

    @Test
    fun preservesCountersWhenQueueIsFullOrWriterFails() = runBlocking {
        val lines = mutableListOf<String>()
        var attempts = 0
        val monitor = coroutineScope {
            val sink = Monitoring(this, capacity = 2) {
                if (++attempts == 1) error("private exception")
                lines.add(it)
            }
            sink.record(ServerReady(8080))
            sink.record(SubscriptionClosed(403, 52, 3))
            sink.record(RpcCompleted(500, 11))
            sink.record(SyncEvent.NOTIFIED)
            sink.record(CacheEvent.HIT)
            sink.record(CacheEvent.MISS)
            sink.record(CacheEvent.FAILURE)
            withPlugins(listOf(sink)) { sink }
        }
        assertEquals(
            Metrics(
                calls = 1, failures = 1, subscriptionsClosed = 1, acknowledged = 3, notifications = 1,
                dropped = 1, writeFailures = 1, cacheHits = 1, cacheMisses = 1, cacheFailures = 1,
                rpcLatency = LatencyHistogram().record(11),
                rpcRoutes = mapOf(RpcRouteKey("other", "5xx") to LatencyHistogram().record(11)),
            ),
            monitor.snapshot(),
        )
        val line = lines.single()
        assertFalse("private" in line || '\n' in line)
        val json = Json.parseToJsonElement(line).jsonObject
        assertEquals("sync.closed", json.getValue("event").jsonPrimitive.content)
        assertEquals("WARN", json.getValue("level").jsonPrimitive.content)
        assertEquals("3", json.getValue("acknowledged").jsonPrimitive.content)
        assertEquals(
            setOf("timestamp", "event", "level", "status", "duration_ms", "acknowledged",
                "rpc_total", "rpc_5xx_total", "subscriptions_closed_total", "acknowledged_total",
                "cache_hits_total", "cache_misses_total", "cache_failures_total",
                "notifications_total", "disconnects_total", "dropped_total", "write_failures_total"),
            json.keys,
        )
    }

    @Test
    fun escapesStringsAndResetsTheLineAfterEachEvent() = runBlocking {
        val lines = mutableListOf<String>()
        val value = "quoted\"\\\n\t\u0000中文"
        coroutineScope {
            val sink = Monitoring(this) { lines.add(it) }
            sink.record(RpcCompleted(200, 1, procedure = value))
            sink.record(RpcCompleted(204, 0))
            withPlugins(listOf(sink)) {}
        }
        assertEquals(2, lines.size)
        assertEquals(false, lines.first().contains('\n'))
        assertEquals(value, Json.parseToJsonElement(lines.first()).jsonObject.getValue("procedure").jsonPrimitive.content)
        assertEquals(null, Json.parseToJsonElement(lines.last()).jsonObject["procedure"])
    }

    @Test
    fun emitsTraceCorrelationFieldsFromCompletedEvents() = runBlocking {
        val lines = mutableListOf<String>()
        coroutineScope {
            val sink = Monitoring(this) { lines.add(it) }
            sink.record(RpcCompleted(200, 12, "request-1", "trace-1", "user.get"))
            sink.record(SubscriptionClosed(200, 30, 2, "request-2", "trace-2"))
            withPlugins(listOf(sink)) {}
        }
        val events = lines.map { Json.parseToJsonElement(it).jsonObject }
        val rpc = events.first()
        assertEquals("rpc.completed", rpc.getValue("event").jsonPrimitive.content)
        assertEquals("request-1", rpc.getValue("request_id").jsonPrimitive.content)
        assertEquals("trace-1", rpc.getValue("trace_id").jsonPrimitive.content)
        assertEquals("user.get", rpc.getValue("procedure").jsonPrimitive.content)
        val closed = events.last()
        assertEquals("sync.closed", closed.getValue("event").jsonPrimitive.content)
        assertEquals("request-2", closed.getValue("request_id").jsonPrimitive.content)
        assertEquals("trace-2", closed.getValue("trace_id").jsonPrimitive.content)
    }
}
