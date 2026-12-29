package io.kotandem.monitoring.tracing

import kotlin.time.Instant

/** 已完成追踪条目的类型：普通 RPC 调用或关闭的同步订阅。 */
enum class TraceSpanKind { RPC, SUBSCRIPTION }

/**
 * 已完成调用的最小安全 span，只含关联标识、公开路由、状态、耗时和起止时间，不保存载荷、用户标识或异常文本。
 *
 * 时间使用 UTC epoch 纳秒，便于直接映射 OTLP 的 startTimeUnixNano 与 endTimeUnixNano。
 * 新增字段均有默认值，旧的六参数构造仍然可用；没有可用追踪信息时标识与时间为 null。
 * status 是业务/HTTP 风格的状态码，isError 只按 status >= 500 派生，与 rpc_5xx_total 口径一致。
 */
data class TraceSpan(
    val traceId: String,
    val requestId: String?,
    val kind: TraceSpanKind,
    val status: Int,
    val durationMillis: Long,
    val procedure: String? = null,
    /** span 开始的 UTC epoch 纳秒，由完成时间减去非负耗时推算；旧构造器或未知时间时为 null。 */
    val startTimeUnixNano: Long? = null,
    /** span 完成的 UTC epoch 纳秒；旧构造器或未知时间时为 null。 */
    val endTimeUnixNano: Long? = null,
    /** 本地 span 的 16 位小写十六进制标识；旧构造器或尚未生成时为 null。 */
    val spanId: String? = null,
    /** 入站 traceparent 携带的上游 span 标识；没有可用上游信息时为 null。 */
    val parentSpanId: String? = null,
    /** 是否按服务端失败口径计入错误；默认只由 status >= 500 决定。 */
    val isError: Boolean = status >= 500,
)

/** 最近已完成 span 的有界快照，可按 traceId 聚合查看同一次追踪的各个条目。 */
data class TraceSnapshot(
    val spans: List<TraceSpan> = emptyList(),
    val dropped: Long = 0,
    /** 每完成并追加一个 span 递增一次；导出器据此只发送新增条目，旧构造器默认为零。 */
    val sequence: Long = 0,
) {
    /** 按 traceId 分组，保持每个 trace 内 span 的完成顺序。 */
    fun byTraceId(): Map<String, List<TraceSpan>> = spans.groupBy(TraceSpan::traceId)
}

private const val BLOCK_SIZE = 8

/** 不可变追踪窗口。写入只复制块索引和命中的一块，读取快照时才按完成顺序展开。 */
internal class TraceWindow private constructor(
    private val capacity: Int,
    private val sequence: Long,
    private val blocks: Array<Array<TraceSpan?>>,
) {
    constructor(capacity: Int) : this(
        capacity.also { require(it > 0) { "Trace snapshot capacity must be positive" } },
        0L,
        Array((capacity - 1) / BLOCK_SIZE + 1) { arrayOfNulls(BLOCK_SIZE) },
    )

    fun append(span: TraceSpan): TraceWindow {
        val slot = (sequence % capacity).toInt()
        val index = slot / BLOCK_SIZE
        val next = blocks.copyOf()
        next[index] = blocks[index].copyOf().also { it[slot % BLOCK_SIZE] = span }
        return TraceWindow(capacity, sequence + 1, next)
    }

    fun snapshot(): TraceSnapshot {
        val size = minOf(sequence, capacity.toLong()).toInt()
        val dropped = sequence - size
        val spans = buildList(size) {
            for (position in dropped until sequence) {
                val slot = (position % capacity).toInt()
                add(checkNotNull(blocks[slot / BLOCK_SIZE][slot % BLOCK_SIZE]))
            }
        }
        return TraceSnapshot(spans, dropped, sequence)
    }
}

internal const val NANOS_PER_MILLISECOND: Long = 1_000_000L

private const val NANOS_PER_SECOND: Long = 1_000_000_000L

private const val MAX_EPOCH_SECONDS: Long = Long.MAX_VALUE / NANOS_PER_SECOND

/** 把 UTC 时间转为可放入 Long 的 epoch 纳秒；超出可表示范围或早于纪元时返回 null。 */
internal fun Instant.toEpochNanosecondsOrNull(): Long? {
    val seconds = epochSeconds
    if (seconds < 0 || seconds > MAX_EPOCH_SECONDS) return null
    return seconds * NANOS_PER_SECOND + nanosecondsOfSecond
}
