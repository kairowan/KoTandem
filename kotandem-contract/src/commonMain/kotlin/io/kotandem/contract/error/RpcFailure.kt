package io.kotandem.contract.error

import kotlinx.serialization.Serializable
import io.kotandem.contract.validation.FieldViolation

/** 定义允许跨进程返回的稳定错误码和对应的 HTTP 状态。 */
enum class RpcError(val code: String, val status: Int) {
    INVALID_REQUEST("invalid_request", 400),
    UNAUTHENTICATED("unauthenticated", 401),
    FORBIDDEN("forbidden", 403),
    NOT_FOUND("not_found", 404),
    CONFLICT("conflict", 409),
    TOO_LARGE("payload_too_large", 413),
    UNSUPPORTED_MEDIA("unsupported_media_type", 415),
    RATE_LIMITED("rate_limited", 429),
    INTERNAL("internal_error", 500),
    OUTCOME_UNKNOWN("outcome_unknown", 500),
    DEADLINE_EXCEEDED("deadline_exceeded", 504),
    OVERLOADED("overloaded", 503),
    UNAVAILABLE("service_unavailable", 503),
    UNKNOWN("unknown_error", 502),
}

/** 在网络上传递错误码，禁止附加异常消息和堆栈。 */
@Serializable
data class ErrorBody(val code: String, val fields: List<FieldViolation> = emptyList())

/** 为协议错误与客户端本地故障提供统一的捕获入口，协程取消独立传播。 */
abstract class KoTandemException(val code: String, cause: Throwable? = null) : Exception(code, cause)

/** 表示协议拒绝或业务失败，保留稳定的 RPC 错误类型。 */
class RpcFailure(
    val error: RpcError,
    val fields: List<FieldViolation> = emptyList(),
) : KoTandemException(error.code)
