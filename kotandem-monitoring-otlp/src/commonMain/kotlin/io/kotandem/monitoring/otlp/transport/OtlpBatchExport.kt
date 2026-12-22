package io.kotandem.monitoring.otlp.transport

import io.kotandem.core.lifecycle.Resource
import io.kotandem.monitoring.export.OtlpJsonExporter
import io.kotandem.monitoring.export.OtlpJsonTransport
import io.kotandem.monitoring.lifecycle.Monitoring
import io.kotandem.monitoring.tracing.TraceSnapshot
import io.kotandem.monitoring.tracing.TraceSpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Project Name: KoTandem
 * Class Name: OtlpExportPolicy
 * Description: 控制 OTLP 增量导出的采样间隔、有界队列、每批尝试上限和关闭排空时限。
 */
data class OtlpExportPolicy(
    val intervalMillis: Long = 15_000,
    val queueCapacity: Int = 8,
    val maxAttempts: Int = 3,
    val retryBackoffMillis: Long = 250,
    val maxRetryBackoffMillis: Long = 5_000,
    val shutdownTimeoutMillis: Long = 5_000,
) {
    init {
        require(intervalMillis > 0) { "Invalid OTLP export interval" }
        require(queueCapacity in 1..1024) { "Invalid OTLP queue capacity" }
        require(maxAttempts in 1..16) { "Invalid OTLP attempt budget" }
        require(retryBackoffMillis >= 0 && maxRetryBackoffMillis >= retryBackoffMillis) {
            "Invalid OTLP retry backoff"
        }
        require(shutdownTimeoutMillis > 0) { "Invalid OTLP shutdown timeout" }
    }
}

/**
 * Project Name: KoTandem
 * Class Name: OtlpExportStats
 * Description: 记录增量 OTLP 导出的已发送批次、已发送 span、重试及丢弃计数，不含追踪内容。
 */
data class OtlpExportStats(
    val sentBatches: Long = 0,
    val sentSpans: Long = 0,
    val failedBatches: Long = 0,
    val retryAttempts: Long = 0,
    val droppedBatches: Long = 0,
    val droppedSpans: Long = 0,
)

/**
 * Project Name: KoTandem
 * Class Name: OtlpBatchExporter
 * Description: 按 trace 快照序号只发送新增 span，以有界队列隔离采集器失败并在关闭时排空。
 *
 * [scope] 持有 ticker 和发送协程；调用方须在取消该作用域之前调用 [close]。关闭时先停止抽样，
 * 再关闭队列并等待发送协程排空；超时则取消发送。采集器连续失败只计入统计，后续批次继续发送。
 * 传输对象的关闭由调用方负责。生产者和消费者共享的统计通过 [StateFlow] 原子更新。
 */
class OtlpBatchExporter(
    private val scope: CoroutineScope,
    private val monitoring: Monitoring,
    private val transport: OtlpJsonTransport,
    val policy: OtlpExportPolicy = OtlpExportPolicy(),
) : Resource {
    private val queue = Channel<List<TraceSpan>>(policy.queueCapacity)
    private val lock = Mutex()
    private val mutableStats = MutableStateFlow(OtlpExportStats())
    private var started = false
    private var closed = false
    private var lastQueuedSequence = 0L
    private var producer: Job? = null
    private var consumer: Job? = null

    /** 当前累计统计；只包含安全计数，不包含 tracker、trace 或采集器错误文本。 */
    val stats: StateFlow<OtlpExportStats> = mutableStats.asStateFlow()

    /** 启动后台抽样和发送；重复启动无效果，已关闭后启动会失败。 */
    override suspend fun start() {
        lock.withLock {
            check(!closed) { "OTLP exporter is closed" }
            if (started) return
            started = true
            producer = scope.launch { produce() }
            consumer = scope.launch { consume() }
        }
    }

    /**
     * 停止抽样并关闭排空。无限等待不会超过 [OtlpExportPolicy.shutdownTimeoutMillis]；
     * 关闭后不能再次启动，重复关闭无操作且不会重复取消协程。
     */
    override suspend fun close() {
        val active = lock.withLock {
            if (closed) return
            closed = true
            started
        }
        if (!active) {
            queue.close()
            return
        }
        withContext(NonCancellable) {
            producer?.cancelAndJoin()
            queue.close()
            val drained = withTimeoutOrNull(policy.shutdownTimeoutMillis) { consumer?.join() }
            if (drained == null) consumer?.cancelAndJoin()
        }
    }

    private suspend fun produce() {
        while (currentCoroutineContext().isActive) {
            sample()
            delay(policy.intervalMillis)
        }
    }

    private fun sample() {
        val snapshot = monitoring.traceSnapshot()
        val sequence = snapshot.sequence
        if (sequence <= lastQueuedSequence) {
            if (sequence < lastQueuedSequence) lastQueuedSequence = sequence
            return
        }
        val delta = sequence - lastQueuedSequence
        lastQueuedSequence = sequence
        val available = snapshot.spans.size.toLong()
        if (delta > available) {
            record { it.copy(droppedSpans = it.droppedSpans + (delta - available)) }
        }
        val count = minOf(delta, available).toInt()
        if (count <= 0) return
        val spans = snapshot.spans.takeLast(count)
        if (queue.trySend(spans).isFailure) {
            record { it.copy(droppedBatches = it.droppedBatches + 1, droppedSpans = it.droppedSpans + spans.size) }
        }
    }

    private suspend fun consume() {
        for (spans in queue) {
            deliver(spans)
        }
    }

    private suspend fun deliver(spans: List<TraceSpan>) {
        val payload = OtlpJsonExporter.encode(TraceSnapshot(spans = spans))
        var attempt = 1
        while (true) {
            try {
                transport.send(payload)
                record { it.copy(sentBatches = it.sentBatches + 1, sentSpans = it.sentSpans + spans.size) }
                return
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (attempt >= policy.maxAttempts) {
                    record { it.copy(failedBatches = it.failedBatches + 1, droppedSpans = it.droppedSpans + spans.size) }
                    return
                }
                record { it.copy(retryAttempts = it.retryAttempts + 1) }
                delay(backoff(attempt))
                attempt += 1
            }
        }
    }

    private fun backoff(attempt: Int): Long {
        var value = policy.retryBackoffMillis
        repeat(attempt - 1) {
            if (value >= policy.maxRetryBackoffMillis) return policy.maxRetryBackoffMillis
            value = minOf(value * 2, policy.maxRetryBackoffMillis)
        }
        return minOf(value, policy.maxRetryBackoffMillis)
    }

    private fun record(change: (OtlpExportStats) -> OtlpExportStats) {
        mutableStats.update(change)
    }
}
