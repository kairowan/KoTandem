package io.kotandem.monitoring.tracing

import io.kotandem.core.context.RequestContext
import kotlin.random.Random

/**
 * Project Name: KoTandem
 * Class Name: SpanContext
 * Description: 保存一次服务端操作的 W3C traceId、本地 spanId、上游 parentSpanId 与采样位，只包含十六进制追踪标识。
 *
 * 构造时校验所有标识：traceId 为 32 位小写十六进制，spanId 与 parentSpanId 为 16 位小写十六进制，且都不能全零。
 * RequestContext 目前不保存上游 spanId，所以从上下文建立的 span 没有 parentSpanId；有入站 traceparent 时优先使用它。
 */
data class SpanContext(
    val traceId: String,
    val spanId: String,
    val parentSpanId: String? = null,
    val sampled: Boolean = true,
) {
    init {
        require(Traceparent.isValidTraceId(traceId)) { "Invalid span trace ID" }
        require(Traceparent.isValidSpanId(spanId)) { "Invalid span ID" }
        require(parentSpanId == null || Traceparent.isValidSpanId(parentSpanId)) { "Invalid parent span ID" }
    }

    /** 把当前 span 序列化为 W3C traceparent，供下游以当前 spanId 作为 parent-id。 */
    fun toTraceparent(): String = Traceparent(traceId, spanId, sampled).format()

    companion object {
        /**
         * 从合法入站 traceparent 建立新的本地子 span：沿用 traceId 与采样位，
         * parentSpanId 取入站 parent-id，并生成新的本地 spanId。非法头部返回 null。
         */
        fun fromTraceparent(traceparent: String, random: Random = Random.Default): SpanContext? {
            val parsed = Traceparent.parse(traceparent) ?: return null
            return SpanContext(
                traceId = parsed.traceId,
                spanId = Traceparent.newSpanId(random),
                parentSpanId = parsed.parentId,
                sampled = parsed.sampled,
            )
        }

        /** 仅从 RequestContext 的 W3C traceId 建立本地 span；没有可用的上游 spanId，因此 parentSpanId 为空。 */
        fun fromRequestContext(context: RequestContext, random: Random = Random.Default): SpanContext? =
            if (Traceparent.isValidTraceId(context.traceId)) {
                SpanContext(traceId = context.traceId, spanId = Traceparent.newSpanId(random))
            } else {
                null
            }

        /**
         * 优先沿用与 RequestContext.traceId 一致的入站 traceparent（保留其 parentSpanId 与采样位），
         * 头部缺失、非法或 traceId 不一致时退回到只依据上下文建立的无父 span。上下文 traceId 不是 W3C 形态时返回 null。
         */
        fun fromRequestContext(
            context: RequestContext,
            traceparent: String?,
            random: Random = Random.Default,
        ): SpanContext? {
            if (!Traceparent.isValidTraceId(context.traceId)) return null
            val parsed = traceparent?.let(Traceparent::parse)
            return if (parsed != null && parsed.traceId == context.traceId) {
                SpanContext(
                    traceId = context.traceId,
                    spanId = Traceparent.newSpanId(random),
                    parentSpanId = parsed.parentId,
                    sampled = parsed.sampled,
                )
            } else {
                SpanContext(traceId = context.traceId, spanId = Traceparent.newSpanId(random))
            }
        }
    }
}
