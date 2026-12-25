package io.kotandem.core.context

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext

/** 为一次逻辑调用计算单调时钟上的剩余时间，不保存原始请求、令牌或数据库连接。 */
class Deadline private constructor(
    private val origin: TimeMark,
    private val timeout: Duration,
) {
    /** 超出预算后返回零，调用方无需自行处理负数。 */
    val remaining: Duration get() = (timeout - origin.elapsedNow()).coerceAtLeast(Duration.ZERO)

    /** 判断当前调用是否已经超过期限。 */
    val expired: Boolean get() = origin.elapsedNow() >= timeout

    /** 返回可交给挂起函数和阻塞驱动的最小剩余毫秒数；不足一毫秒按一毫秒处理。 */
    fun remainingMillis(): Long = remaining.inWholeMilliseconds.coerceAtLeast(1)

    /** 以当前调用起点创建一个严格更短的新期限。 */
    fun cappedBy(timeout: Duration): Deadline {
        require(timeout.isPositive() && timeout.isFinite()) { "Invalid timeout" }
        return if (timeout >= remaining) this else Deadline(origin, origin.elapsedNow() + timeout)
    }

    companion object {
        /** 从当前时刻开始计时，期限必须有限且为正数。 */
        fun after(timeout: Duration, clock: TimeSource = TimeSource.Monotonic): Deadline {
            require(timeout.isPositive() && timeout.isFinite()) { "Invalid timeout" }
            return Deadline(clock.markNow(), timeout)
        }
    }
}

/**
 * 一次逻辑调用的不可变上下文，通过协程上下文在认证、业务、数据与监控之间传播。
 * 只保存标识、已验证身份、期限与可选租户标识；不得加入访问令牌、原始请求或可变连接。
 * 租户标识通过 [withTenant] 与 [withRequestContext] 同 TenantContext 同步，避免两个协程元素互相矛盾。
 */
class RequestContext(
    val requestId: String,
    val traceId: String,
    val principal: Principal? = null,
    val procedure: String,
    val deadline: Deadline? = null,
    val tenantId: String? = null,
) : AbstractCoroutineContextElement(Key) {
    /**
     * Project Name: KoTandem
     * Class Name: Key
     * Description: 协程上下文的稳定键，每个调用使用自己的实例。
     */
    companion object Key : CoroutineContext.Key<RequestContext>

    init {
        require(RequestIds.isValid(requestId)) { "Invalid request ID" }
        require(RequestIds.isValid(traceId)) { "Invalid trace ID" }
        require(procedure.length in 1..128 && !procedure.any(Char::isISOControl)) { "Invalid procedure" }
        require(tenantId == null || TenantId.isValid(tenantId)) { "Invalid tenant ID" }
    }

    /** 在认证或身份换绑后生成同请求的新上下文，原始标识和期限保持不变。 */
    fun withPrincipal(principal: Principal?): RequestContext =
        RequestContext(requestId, traceId, principal, procedure, deadline, tenantId)

    /**
     * 为同请求附带或清除租户标识，其余字段保持原样。
     * 仅修改本对象；需要安装协程作用域时使用 [withTenant]，它会同时更新 TenantContext。
     */
    fun withTenantId(tenantId: String?): RequestContext = copy(tenantId = tenantId)

    /** 为嵌套工作收紧期限，不延长或替换外层预算。 */
    fun withTimeout(timeout: Duration): RequestContext =
        copy(deadline = deadline?.cappedBy(timeout) ?: Deadline.after(timeout))

    private fun copy(
        requestId: String = this.requestId,
        traceId: String = this.traceId,
        principal: Principal? = this.principal,
        procedure: String = this.procedure,
        deadline: Deadline? = this.deadline,
        tenantId: String? = this.tenantId,
    ) = RequestContext(requestId, traceId, principal, procedure, deadline, tenantId)
}

/** 校验并生成请求关联标识；只接受有界可见 ASCII，不把任意客户端文本带入日志。 */
object RequestIds {
    /** 判断外部传入的请求或追踪标识能否安全写入上下文与日志。 */
    fun isValid(value: String): Boolean = value.length in 1..64 && value.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == ':' || it == '-'
    }

    /** 生成随机请求编号，Worker 上并发调用互不依赖。 */
    fun next(): String = Random.Default.nextBytes(16).toHex()

    /** 生成 32 位十六进制追踪标识，符合常见追踪系统的标识长度。 */
    fun nextTrace(): String = Random.Default.nextBytes(16).toHex()
}

/** 读取当前协程的请求上下文；不存在时明确失败，避免把共享状态误当请求身份。 */
suspend fun currentRequestContext(): RequestContext =
    requestContextOrNull() ?: error("No request context")

/** 供可选集成读取上下文，后台任务和启动阶段没有请求时返回 null。 */
suspend fun requestContextOrNull(): RequestContext? = currentCoroutineContext()[RequestContext]

/**
 * 在调用作用域内安装不可变上下文，退出时恢复之前的上下文。
 * 已有租户作用域时，传入上下文未声明 tenantId 会继承当前租户；声明了 tenantId 时以它为准并同步
 * TenantContext。退出后外层请求与租户元素一并恢复。
 */
suspend fun <T> withRequestContext(context: RequestContext, block: suspend CoroutineScope.() -> T): T {
    val current = currentCoroutineContext()
    val scopedTenant = current[TenantContext]
    val declared = context.tenantId
    return when {
        declared != null -> {
            val tenant = if (scopedTenant?.tenantId?.value == declared) scopedTenant
            else TenantContext(TenantId.parse(declared))
            withContext(context + tenant, block)
        }
        scopedTenant != null -> withContext(context.withTenantId(scopedTenant.tenantId.value), block)
        else -> withContext(context, block)
    }
}

private fun ByteArray.toHex(): String = buildString(size * 2) {
    for (byte in this@toHex) {
        val value = byte.toInt() and 0xff
        append(hexDigits[value ushr 4])
        append(hexDigits[value and 0x0f])
    }
}

private const val hexDigits = "0123456789abcdef"
