package io.kotandem.monitoring.export

import io.kotandem.monitoring.metrics.procedureLabel
import io.kotandem.monitoring.tracing.TraceSnapshot
import io.kotandem.monitoring.tracing.TraceSpan
import io.kotandem.monitoring.tracing.TraceSpanKind
import io.kotandem.monitoring.tracing.Traceparent

/**
 * Project Name: KoTandem
 * Class Name: OtlpJsonExporter
 * Description: 把最近完成的追踪快照手写编码为 OpenTelemetry OTLP JSON，不依赖采集器或网络库。
 *
 * 只输出 resourceSpans、resource、scopeSpans、scope 与 spans 等 OTLP JSON 标准字段。时间使用 UTC epoch 纳秒，
 * 按 protobuf JSON 约定写成十进制字符串；traceId/spanId 必须是 W3C 小写十六进制。缺少时间或标识的 span
 * 以及非 W3C traceId 的 span 会保留在本地快照但不进入导出，避免伪造关联。空快照输出 `{"resourceSpans":[]}`。
 * 属性键固定，值只含受控枚举、数值和已经规范化的公开过程名，不采集载荷、用户标识或异常文本。
 */
object OtlpJsonExporter {
    /** OTLP/HTTP JSON 请求体使用的 Content-Type。 */
    const val CONTENT_TYPE: String = "application/json"

    /** OTLP/HTTP 默认 traces 端点路径；真实发送未在本模块实现。 */
    const val HTTP_TRACES_PATH: String = "/v1/traces"

    /** 生成 scope.name，稳定标识 KoTandem 监控模块。 */
    const val SCOPE_NAME: String = "io.kotandem.monitoring"

    private const val OTLP_SPAN_KIND_SERVER: Int = 2
    private const val OTLP_STATUS_CODE_OK: Int = 1
    private const val OTLP_STATUS_CODE_ERROR: Int = 2

    /**
     * 把快照编码为 OTLP JSON ExportTraceServiceRequest，并保留输入中 span 的先后顺序。
     *
     * @param snapshot 最近完成的追踪快照；空快照返回合法的空 resourceSpans。
     * @param serviceName 写入 resource 属性 service.name 的服务名，默认 Kotandem。
     */
    fun encode(snapshot: TraceSnapshot, serviceName: String = "kotandem"): String {
        val exportable = snapshot.spans.filter(::isExportable)
        if (exportable.isEmpty()) return "{\"resourceSpans\":[]}"
        return buildString {
            append("{\"resourceSpans\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":")
            appendJsonString(serviceName)
            append("}}]},\"scopeSpans\":[{\"scope\":{\"name\":")
            appendJsonString(SCOPE_NAME)
            append("},\"spans\":[")
            exportable.forEachIndexed { index, span ->
                if (index > 0) append(',')
                appendSpan(span)
            }
            append("]}]}]}")
        }
    }

    private fun isExportable(span: TraceSpan): Boolean {
        val start = span.startTimeUnixNano ?: return false
        val end = span.endTimeUnixNano ?: return false
        val spanId = span.spanId ?: return false
        return Traceparent.isValidTraceId(span.traceId) &&
            Traceparent.isValidSpanId(spanId) &&
            start >= 0 &&
            end >= start &&
            (span.parentSpanId == null || Traceparent.isValidSpanId(span.parentSpanId))
    }

    private fun StringBuilder.appendSpan(span: TraceSpan) {
        val start = span.startTimeUnixNano ?: return
        val end = span.endTimeUnixNano ?: return
        val spanId = span.spanId ?: return
        append("{\"traceId\":")
        appendJsonString(span.traceId)
        append(",\"spanId\":")
        appendJsonString(spanId)
        span.parentSpanId?.let { parentSpanId ->
            if (Traceparent.isValidSpanId(parentSpanId)) {
                append(",\"parentSpanId\":")
                appendJsonString(parentSpanId)
            }
        }
        append(",\"name\":")
        appendJsonString(spanName(span))
        append(",\"kind\":")
        append(OTLP_SPAN_KIND_SERVER)
        append(",\"startTimeUnixNano\":\"")
        append(start)
        append("\",\"endTimeUnixNano\":\"")
        append(end)
        append("\",\"status\":{\"code\":")
        append(if (span.isError) OTLP_STATUS_CODE_ERROR else OTLP_STATUS_CODE_OK)
        append("},\"attributes\":[")
        appendAttribute("kotandem.span.kind", "stringValue", if (span.kind == TraceSpanKind.RPC) "rpc" else "subscription")
        append(',')
        appendAttribute("kotandem.status", "intValue", span.status.toString())
        append(',')
        appendAttribute("kotandem.error", "boolValue", span.isError.toString())
        append(',')
        appendAttribute("kotandem.duration_ms", "intValue", span.durationMillis.coerceAtLeast(0).toString())
        if (span.kind == TraceSpanKind.RPC && span.procedure != null) {
            append(',')
            appendAttribute("kotandem.rpc.procedure", "stringValue", procedureLabel(span.procedure))
        }
        append("]}")
    }

    private fun spanName(span: TraceSpan): String = when (span.kind) {
        TraceSpanKind.RPC -> span.procedure ?: "rpc"
        TraceSpanKind.SUBSCRIPTION -> "subscription"
    }

    private fun StringBuilder.appendAttribute(key: String, valueType: String, value: String) {
        append("{\"key\":")
        appendJsonString(key)
        append(",\"value\":{")
        appendJsonString(valueType)
        append(':')
        if (valueType == "boolValue") {
            append(value)
        } else {
            // OTLP JSON 按 protobuf 约定把 int64 的 intValue 写成十进制字符串。
            appendJsonString(value)
        }
        append("}}")
    }
}

private fun StringBuilder.appendJsonString(value: String) {
    append('"')
    for (character in value) {
        when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\u2028' -> append("\\u2028")
            '\u2029' -> append("\\u2029")
            else -> if (character < ' ') appendUnicodeEscape(character.code) else append(character)
        }
    }
    append('"')
}

private fun StringBuilder.appendUnicodeEscape(code: Int) {
    append("\\u")
    append(HEX_DIGITS[(code shr 12) and 0x0f])
    append(HEX_DIGITS[(code shr 8) and 0x0f])
    append(HEX_DIGITS[(code shr 4) and 0x0f])
    append(HEX_DIGITS[code and 0x0f])
}

private const val HEX_DIGITS = "0123456789abcdef"
