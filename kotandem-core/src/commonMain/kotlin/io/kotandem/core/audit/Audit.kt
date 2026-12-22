package io.kotandem.core.audit

import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.requestContextOrNull

/** 审计记录的结果类别，只表示业务动作的公开结论。 */
enum class AuditResult { SUCCESS, DENIED, FAILURE }

/**
 * 一条经过字段白名单的审计记录。不得加入令牌、请求体、密码、SQL 参数或原始异常。
 * 主体、请求和追踪标识来自当前 [RequestContext]，缺失时可以为空。
 */
data class AuditEvent(
    val action: String,
    val result: AuditResult,
    val actor: String? = null,
    val targetType: String? = null,
    val targetId: String? = null,
    val requestId: String? = null,
    val traceId: String? = null,
) {
    init {
        require(action.matches(Regex("[a-z][a-z0-9_.-]{0,63}"))) { "Invalid audit action" }
        require(actor == null || validLabel(actor)) { "Invalid audit actor" }
        require(targetType == null || validLabel(targetType)) { "Invalid audit target type" }
        require(targetId == null || validLabel(targetId)) { "Invalid audit target ID" }
    }
}

/** 审计出口实现，负责持久化或异步投递；应使用独立通道，不能向业务日志写入敏感载荷。 */
fun interface AuditSink {
    /** 接收已构造的审计记录，失败由应用按审计策略处理。 */
    suspend fun write(event: AuditEvent)
}

/**
 * Project Name: KoTandem
 * Class Name: AuditLog
 * Description: 从当前请求上下文补充主体和关联标识，构造字段受限的独立审计事件。
 */
class AuditLog(private val sink: AuditSink) {
    /** 记录一次动作结果；操作者只能来自服务端已验证的请求上下文。 */
    suspend fun record(
        action: String,
        result: AuditResult,
        targetType: String? = null,
        targetId: String? = null,
    ) {
        sink.write(event(action, result, targetType, targetId, requestContextOrNull()))
    }

    internal fun event(
        action: String,
        result: AuditResult,
        targetType: String?,
        targetId: String?,
        context: RequestContext?,
    ): AuditEvent = AuditEvent(
        action = action,
        result = result,
        actor = context?.principal?.subject,
        targetType = targetType,
        targetId = targetId,
        requestId = context?.requestId,
        traceId = context?.traceId,
    )
}

private fun validLabel(value: String): Boolean =
    value.length in 1..128 && value.none { it.isISOControl() } && value == value.trim()
