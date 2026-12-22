package io.kotandem.monitoring.lifecycle

import io.kotandem.core.context.RequestIds
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.logging.CacheEvent
import io.kotandem.core.logging.DatabaseEvent
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.core.logging.RuntimeEvent
import io.kotandem.core.logging.ServerReady
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.core.logging.SyncEvent
import io.kotandem.monitoring.export.OtlpJsonExporter
import io.kotandem.monitoring.metrics.LatencyHistogram
import io.kotandem.monitoring.metrics.PrometheusMetrics
import io.kotandem.monitoring.metrics.RpcRouteKey
import io.kotandem.monitoring.metrics.procedureLabel
import io.kotandem.monitoring.tracing.NANOS_PER_MILLISECOND
import io.kotandem.monitoring.tracing.SpanContext
import io.kotandem.monitoring.tracing.TraceSnapshot
import io.kotandem.monitoring.tracing.TraceSpan
import io.kotandem.monitoring.tracing.TraceSpanKind
import io.kotandem.monitoring.tracing.Traceparent
import io.kotandem.monitoring.tracing.appendSpan
import io.kotandem.monitoring.tracing.toEpochNanosecondsOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Instant

/** 当前实例自启动以来的累计值。通知按唤醒批次统计，订阅确认数在连接关闭时汇总。 */
data class Metrics(
    val calls: Long = 0,
    val failures: Long = 0,
    val subscriptionsClosed: Long = 0,
    val acknowledged: Long = 0,
    val notifications: Long = 0,
    val disconnects: Long = 0,
    val dropped: Long = 0,
    val writeFailures: Long = 0,
    val cacheHits: Long = 0,
    val cacheMisses: Long = 0,
    val cacheFailures: Long = 0,
    val database: DatabaseMetrics? = null,
    /** 全部 RPC 的累计延迟直方图，使用毫秒边界。 */
    val rpcLatency: LatencyHistogram = LatencyHistogram(),
    /** 按公开过程名与状态类别统计的有界延迟直方图，最多 RpcRouteKey.MAX_KEYS 项。 */
    val rpcRoutes: Map<RpcRouteKey, LatencyHistogram> = emptyMap(),
    /** 因路由标签达到上限而未进入 rpcRoutes 的 RPC 次数；全局指标仍照常累计。 */
    val rpcRouteOverflow: Long = 0,
)

/** 保留事件发生时间，慢速出口不会改变日志时间戳。 */
private class Entry(val event: RuntimeEvent, val at: Instant)

/** 在应用的协程作用域内串行输出单行 JSON，业务线程只更新计数并尝试入队。每个实例启动一次。 */
class Monitoring(
    private val scope: CoroutineScope,
    capacity: Int = 256,
    private val write: (String) -> Unit,
) : EventSink, Plugin {
    override val id: String = "monitoring"
    private val queue = Channel<Entry>(capacity.also { require(it in 1..65536) })
    private val counters = MutableStateFlow(Metrics())
    private val traceRing = MutableStateFlow(TraceSnapshot())
    private val started = MutableStateFlow(false)

    /** 读取一致的计数快照，包含尚未输出和因队列满而丢弃的事件。 */
    fun snapshot(): Metrics = counters.value

    /** 读取最近完成调用的有界追踪快照，只包含通过安全标识校验的条目。 */
    fun traceSnapshot(): TraceSnapshot = traceRing.value

    /** 以 Prometheus 文本格式导出当前快照，指标名稳定且时间单位为秒。 */
    fun exportPrometheus(): String = PrometheusMetrics.render(snapshot())

    /** 把当前追踪快照编码为 OTLP JSON；空快照返回合法的空 resourceSpans，非 W3C 标识的 span 不导出。 */
    fun exportOtlpJson(): String = OtlpJsonExporter.encode(traceRing.value)

    override fun record(event: RuntimeEvent) = record(event, null)

    /**
     * 记录事件，并用调用方已建立的 W3C span 上下文补全 RPC/订阅 span 的标识。
     *
     * 与 record(event) 共用计数与日志逻辑，不记录载荷、用户标识或异常文本。仅当 spanContext.traceId 与事件
     * traceId 一致时采用其 spanId 与 parentSpanId；不一致或为 null 时按事件 traceId 生成本地 spanId 且不设父 span。
     * server 接入入站 traceparent 后可调用本重载保留父子关系；当前事件接口本身不携带 span 标识。
     */
    fun record(event: RuntimeEvent, spanContext: SpanContext?) {
        if (event is DatabaseEvent) {
            counters.update { it.copy(database = (it.database ?: DatabaseMetrics()).record(event)) }
            if (event.shouldLog()) enqueue(event)
            return
        }
        counters.update { m ->
            when (event) {
                is RpcCompleted -> m.recordRpc(event)
                is SubscriptionClosed -> m.copy(
                    subscriptionsClosed = m.subscriptionsClosed + 1,
                    acknowledged = m.acknowledged + event.acknowledged,
                )
                CacheEvent.HIT -> m.copy(cacheHits = m.cacheHits + 1)
                CacheEvent.MISS -> m.copy(cacheMisses = m.cacheMisses + 1)
                CacheEvent.FAILURE -> m.copy(cacheFailures = m.cacheFailures + 1)
                SyncEvent.NOTIFIED -> m.copy(notifications = m.notifications + 1)
                SyncEvent.DISCONNECTED -> m.copy(disconnects = m.disconnects + 1)
                else -> m
            }
        }
        when (event) {
            is RpcCompleted -> recordSpan(
                traceId = event.traceId,
                requestId = event.requestId,
                kind = TraceSpanKind.RPC,
                status = event.status,
                durationMillis = event.durationMillis,
                procedure = event.procedure?.let(::procedureLabel),
                spanContext = spanContext,
            )
            is SubscriptionClosed -> recordSpan(
                traceId = event.traceId,
                requestId = event.requestId,
                kind = TraceSpanKind.SUBSCRIPTION,
                status = event.status,
                durationMillis = event.durationMillis,
                procedure = null,
                spanContext = spanContext,
            )
            else -> Unit
        }
        if (event !is CacheEvent && event != SyncEvent.NOTIFIED) enqueue(event)
    }

    private fun recordSpan(
        traceId: String?,
        requestId: String?,
        kind: TraceSpanKind,
        status: Int,
        durationMillis: Long,
        procedure: String?,
        spanContext: SpanContext?,
    ) {
        if (traceId == null || !RequestIds.isValid(traceId)) return
        val context = spanContext?.takeIf { it.traceId == traceId }
        val endTimeUnixNano = Clock.System.now().toEpochNanosecondsOrNull()
        val startTimeUnixNano = endTimeUnixNano?.let { end ->
            val elapsedMillis = durationMillis.coerceAtLeast(0)
            if (elapsedMillis > end / NANOS_PER_MILLISECOND) {
                0L
            } else {
                end - elapsedMillis * NANOS_PER_MILLISECOND
            }
        }
        val span = TraceSpan(
            traceId = traceId,
            requestId = requestId?.takeIf(RequestIds::isValid),
            kind = kind,
            status = status,
            durationMillis = durationMillis,
            procedure = procedure,
            startTimeUnixNano = startTimeUnixNano,
            endTimeUnixNano = endTimeUnixNano,
            spanId = context?.spanId ?: Traceparent.newSpanId(),
            parentSpanId = context?.parentSpanId,
            isError = status >= 500,
        )
        traceRing.update { it.appendSpan(span, TRACE_CAPACITY) }
    }

    private fun enqueue(event: RuntimeEvent) {
        if (queue.trySend(Entry(event, Clock.System.now())).isFailure) {
            counters.update { it.copy(dropped = it.dropped + 1) }
        }
    }

    override fun start(): AutoCloseable {
        check(started.compareAndSet(false, true)) { "Monitoring already started" }
        scope.launch(Dispatchers.IO) {
            try {
                for (event in queue) output(event)
            } finally {
                queue.close()
                while (true) output(queue.tryReceive().getOrNull() ?: break)
            }
        }
        return AutoCloseable { queue.close() }
    }

    private fun output(entry: Entry) {
        try {
            write(encode(entry, snapshot()))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            counters.update { it.copy(writeFailures = it.writeFailures + 1) }
        }
    }

    companion object {
        /** 追踪快照保留的最近已完成 span 数；更早的条目被淘汰并计入 dropped。 */
        const val TRACE_CAPACITY: Int = 64
    }
}

private fun Metrics.recordRpc(event: RpcCompleted): Metrics {
    val updated = copy(
        calls = calls + 1,
        failures = failures + if (event.status >= 500) 1 else 0,
        rpcLatency = rpcLatency.record(event.durationMillis),
    )
    val key = RpcRouteKey.of(event.procedure, event.status)
    val existing = rpcRoutes[key]
    return when {
        existing != null -> updated.copy(rpcRoutes = updated.rpcRoutes + (key to existing.record(event.durationMillis)))
        updated.rpcRoutes.size < RpcRouteKey.MAX_KEYS -> updated.copy(
            rpcRoutes = updated.rpcRoutes + (key to LatencyHistogram().record(event.durationMillis)),
        )
        else -> updated.copy(rpcRouteOverflow = updated.rpcRouteOverflow + 1)
    }
}

private fun encode(entry: Entry, metrics: Metrics): String = buildJsonObject {
    val event = entry.event
    put("timestamp", entry.at.toString())
    val status = when (event) {
        is RpcCompleted -> event.status
        is SubscriptionClosed -> event.status
        else -> null
    }
    val level = when {
        event is DatabaseEvent -> event.level()
        status != null && status >= 500 -> "ERROR"
        status != null && status >= 400 -> "WARN"
        event == SyncEvent.DISCONNECTED || event == SyncEvent.DISABLED -> "WARN"
        else -> "INFO"
    }
    put("level", level)
    when (event) {
        is DatabaseEvent -> databaseEvent(event)
        is ServerReady -> {
            put("event", "server.ready")
            put("port", event.port)
        }
        is RpcCompleted -> {
            put("event", "rpc.completed")
            put("duration_ms", event.durationMillis)
            event.requestId?.let { put("request_id", it) }
            event.traceId?.let { put("trace_id", it) }
            event.procedure?.let { put("procedure", it) }
        }
        is SubscriptionClosed -> {
            put("event", "sync.closed")
            put("duration_ms", event.durationMillis)
            put("acknowledged", event.acknowledged)
            event.requestId?.let { put("request_id", it) }
            event.traceId?.let { put("trace_id", it) }
        }
        is SyncEvent -> put("event", event.code)
        is CacheEvent -> error("Counters are not queued")
    }
    if (status != null) put("status", status)
    metrics.database?.let { put("database", it.json()) }
    put("rpc_total", metrics.calls)
    put("rpc_5xx_total", metrics.failures)
    put("subscriptions_closed_total", metrics.subscriptionsClosed)
    put("acknowledged_total", metrics.acknowledged)
    put("notifications_total", metrics.notifications)
    put("disconnects_total", metrics.disconnects)
    put("cache_hits_total", metrics.cacheHits)
    put("cache_misses_total", metrics.cacheMisses)
    put("cache_failures_total", metrics.cacheFailures)
    put("dropped_total", metrics.dropped)
    put("write_failures_total", metrics.writeFailures)
}.toString()
