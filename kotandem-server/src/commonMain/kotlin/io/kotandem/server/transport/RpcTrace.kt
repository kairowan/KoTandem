package io.kotandem.server.transport

/**
 * Project Name: KoTandem
 * Class Name: RpcTrace
 * Description: 一次已完成 RPC 的请求关联与 W3C 追踪标识，仅供入口按需桥接观测实现。
 *
 * spanId 为本次服务端调用生成的非零 16 位小写十六进制标识；parentSpanId 来自合法入站 traceparent 的
 * parent-id，没有入站 traceparent 时为 null。不携带请求数据、身份、凭证或异常信息。
 */
data class RpcTrace(
    val requestId: String,
    val traceId: String,
    val spanId: String,
    val parentSpanId: String?,
    val sampled: Boolean,
    val procedure: String,
    val status: Int,
    val durationMillis: Long,
    /** 契约声明的 API 版本标签；旧调用没有该信息时为 null。 */
    val apiVersion: String? = null,
    /** 契约的废弃 since；未废弃或旧调用时为 null。 */
    val deprecatedSince: String? = null,
    /** 契约声明的替代方法名；没有时为 null。 */
    val deprecatedReplacement: String? = null,
)
