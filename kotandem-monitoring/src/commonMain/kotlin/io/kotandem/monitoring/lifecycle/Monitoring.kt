package io.kotandem.monitoring.lifecycle

import io.kotandem.core.context.RequestIds
import io.kotandem.core.lifecycle.Plugin
import io.kotandem.core.logging.CacheEvent
import io.kotandem.core.logging.DatabaseEvent
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.PoolChange
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.core.logging.SqlFinished
import io.kotandem.core.logging.RuntimeEvent
import io.kotandem.core.logging.ServerReady
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.core.logging.SyncEvent
import io.kotandem.core.logging.TransactionFinished
import io.kotandem.monitoring.export.OtlpJsonExporter
import io.kotandem.monitoring.metrics.LatencyHistogram
import io.kotandem.monitoring.metrics.PrometheusMetrics
import io.kotandem.monitoring.metrics.RpcRouteKey
import io.kotandem.monitoring.tracing.NANOS_PER_MILLISECOND
import io.kotandem.monitoring.tracing.SpanContext
import io.kotandem.monitoring.tracing.TraceSnapshot
import io.kotandem.monitoring.tracing.TraceSpan
import io.kotandem.monitoring.tracing.TraceSpanKind
import io.kotandem.monitoring.tracing.TraceWindow
import io.kotandem.monitoring.tracing.Traceparent
import io.kotandem.monitoring.tracing.toEpochNanosecondsOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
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
@OptIn(ExperimentalAtomicApi::class)
class Monitoring(
    private val scope: CoroutineScope,
    capacity: Int = 256,
    private val write: (String) -> Unit,
) : EventSink, Plugin {
    override val id: String = "monitoring"
    private val queue = Channel<Entry>(capacity.also { require(it in 1..65536) })
    // 只发布不可变快照，没有流订阅者。按引用比较，避免热点更新反复比较路由表和追踪列表。
    private val counters = AtomicReference(Metrics())
    // 借用和归还只更新池计数，避免在持有池锁时复制整份数据库统计。
    private val pool = AtomicReference<PoolMetrics?>(null)
    private val database = AtomicReference<DatabaseMetrics?>(null)
    private val traceRing = AtomicReference(TraceWindow(TRACE_CAPACITY))
    private val started = AtomicBoolean(false)

    /** 读取一致的计数快照，包含尚未输出和因队列满而丢弃的事件。 */
    fun snapshot(): Metrics = readCounters { current, db ->
        if (db == null) current else current.copy(database = db)
    }

    private inline fun <T> readCounters(read: (Metrics, DatabaseMetrics?) -> T): T {
        while (true) {
            val current = counters.load()
            val db = database.load()
            val borrowed = pool.load()
            // 不可变快照不会复用旧引用。两侧计数均未替换时，三份数据在读取池计数时一致。
            if (db !== database.load() || current !== counters.load()) continue
            val combined = when {
                borrowed == null -> db
                db == null -> DatabaseMetrics(pool = borrowed)
                else -> db.copy(pool = borrowed)
            }
            return read(current, combined)
        }
    }

    /** 读取最近完成调用的有界追踪快照，只包含通过安全标识校验的条目。 */
    fun traceSnapshot(): TraceSnapshot = traceRing.load().snapshot()

    /** 以 Prometheus 文本格式导出当前快照，指标名稳定且时间单位为秒。 */
    fun exportPrometheus(): String = PrometheusMetrics.render(snapshot())

    /** 把当前追踪快照编码为 OTLP JSON；空快照返回合法的空 resourceSpans，非 W3C 标识的 span 不导出。 */
    fun exportOtlpJson(): String = OtlpJsonExporter.encode(traceSnapshot())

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
            when (event) {
                is SqlFinished, is TransactionFinished, PoolChange.INTERCEPTOR_FAILED ->
                    database.update { (it ?: DatabaseMetrics()).record(event) }
                else -> pool.update { (it ?: PoolMetrics()).record(event) }
            }
            if (event.shouldLog()) enqueue(event)
            return
        }
        if (event is RpcCompleted) {
            val key = RpcRouteKey.of(event.procedure, event.status)
            counters.update { it.recordRpc(event, key) }
            recordSpan(
                traceId = event.traceId,
                requestId = event.requestId,
                kind = TraceSpanKind.RPC,
                status = event.status,
                durationMillis = event.durationMillis,
                procedure = event.procedure?.let { key.procedure },
                spanContext = spanContext,
            )
            enqueue(event)
            return
        }
        if (event is SubscriptionClosed) {
            counters.update {
                it.copy(
                    subscriptionsClosed = it.subscriptionsClosed + 1,
                    acknowledged = it.acknowledged + event.acknowledged,
                )
            }
            recordSpan(
                traceId = event.traceId,
                requestId = event.requestId,
                kind = TraceSpanKind.SUBSCRIPTION,
                status = event.status,
                durationMillis = event.durationMillis,
                procedure = null,
                spanContext = spanContext,
            )
            enqueue(event)
            return
        }
        counters.update { m ->
            when (event) {
                CacheEvent.HIT -> m.copy(cacheHits = m.cacheHits + 1)
                CacheEvent.MISS -> m.copy(cacheMisses = m.cacheMisses + 1)
                CacheEvent.FAILURE -> m.copy(cacheFailures = m.cacheFailures + 1)
                SyncEvent.NOTIFIED -> m.copy(notifications = m.notifications + 1)
                SyncEvent.DISCONNECTED -> m.copy(disconnects = m.disconnects + 1)
                else -> m
            }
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
        traceRing.update { it.append(span) }
    }

    private fun enqueue(event: RuntimeEvent) {
        if (queue.trySend(Entry(event, Clock.System.now())).isFailure) {
            counters.update { it.copy(dropped = it.dropped + 1) }
        }
    }

    override fun start(): AutoCloseable {
        check(started.compareAndSet(false, true)) { "Monitoring already started" }
        scope.launch(Dispatchers.IO) {
            val line = LogLine()
            try {
                for (event in queue) output(event, line)
            } finally {
                queue.close()
                while (true) output(queue.tryReceive().getOrNull() ?: break, line)
            }
        }
        return AutoCloseable { queue.close() }
    }

    private fun output(entry: Entry, line: LogLine) {
        try {
            write(readCounters { current, db -> line.encode(entry, current, db) })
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

private fun Metrics.recordRpc(event: RpcCompleted, key: RpcRouteKey): Metrics {
    val existing = rpcRoutes[key]
    val overflow = existing == null && rpcRoutes.size >= RpcRouteKey.MAX_KEYS
    val latency = rpcLatency.record(event.durationMillis)
    val routes = when {
        overflow -> rpcRoutes
        // 只有同一个路由和状态类别时，两份不可变快照始终相同。出现第二个键后分别累计。
        calls == 0L || existing === rpcLatency -> mapOf(key to latency)
        else -> rpcRoutes + (key to (existing ?: LatencyHistogram()).record(event.durationMillis))
    }
    return copy(
        calls = calls + 1,
        failures = failures + if (event.status >= 500) 1 else 0,
        rpcLatency = latency,
        rpcRoutes = routes,
        rpcRouteOverflow = rpcRouteOverflow + if (overflow) 1 else 0,
    )
}

private fun LogLine.encode(entry: Entry, metrics: Metrics, db: DatabaseMetrics?): String = encode {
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
    db?.let { database(it) }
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
}
