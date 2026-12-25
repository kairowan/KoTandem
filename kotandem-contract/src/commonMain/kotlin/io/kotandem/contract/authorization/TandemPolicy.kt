package io.kotandem.contract.authorization

import io.kotandem.contract.error.BusinessError
import io.kotandem.contract.error.BusinessException

/**
 * 端云同构业务策略决策结果；客户端可离线 0ms 判定按钮可见性或禁用原因，
 * 服务端在同一份 Kotlin 策略上调用 [requireAllowed] 即可强制兜底并抛出稳定的 [BusinessException]。
 */
sealed interface PolicyDecision {
    /** 策略是否允许执行。 */
    val allowed: Boolean

    /** 拒绝时携带的稳定业务错误码，允许时为 null。 */
    val denialCode: String?

    /**
     * Project Name: KoTandem
     * Class Name: Allow
     * Description: 表示业务策略校验通过，客户端与服务端均允许继续执行。
     */
    data object Allow : PolicyDecision {
        override val allowed: Boolean = true
        override val denialCode: String? = null
    }

    /**
     * Project Name: KoTandem
     * Class Name: Deny
     * Description: 表示业务策略拒绝，携带跨端稳定错误码与 HTTP 状态码。
     */
    data class Deny(
        val code: String,
        val status: Int = 403,
    ) : PolicyDecision {
        init {
            require(code.matches(policyCodePattern)) { "Invalid policy denial code" }
            require(status in 400..599) { "Invalid policy denial status" }
        }

        override val allowed: Boolean = false
        override val denialCode: String = code
    }
}

/**
 * 端云共享的无反射纯函数业务策略端口，例如“订单是否允许取消”、“折扣是否可叠加”。
 * 放在共享 `contract` 模块中编译到全部客户端与原生服务端，消除前后端规则漂移。
 */
fun interface TandemPolicy<in Subject> {
    /** 评估 [subject] 并返回 [PolicyDecision.Allow] 或 [PolicyDecision.Deny]。 */
    fun evaluate(subject: Subject): PolicyDecision
}

/** 将两个同构策略按短路与（AND）组合：前一项拒绝时立即返回该拒绝原因。 */
infix fun <T> TandemPolicy<T>.and(other: TandemPolicy<T>): TandemPolicy<T> = TandemPolicy { subject ->
    when (val first = evaluate(subject)) {
        is PolicyDecision.Deny -> first
        PolicyDecision.Allow -> other.evaluate(subject)
    }
}

/** 将两个同构策略按短路或（OR）组合：任一项允许即放行，均拒绝时返回最后一项拒绝原因。 */
infix fun <T> TandemPolicy<T>.or(other: TandemPolicy<T>): TandemPolicy<T> = TandemPolicy { subject ->
    when (evaluate(subject)) {
        PolicyDecision.Allow -> PolicyDecision.Allow
        is PolicyDecision.Deny -> other.evaluate(subject)
    }
}

/** 在服务端或业务入口强制执行策略决策；若为 [PolicyDecision.Deny] 则抛出对应 [BusinessException]。 */
fun PolicyDecision.requireAllowed() {
    if (this is PolicyDecision.Deny) {
        throw BusinessException(PolicyBusinessError(code, status))
    }
}

/** 直接对 [subject] 执行策略并强制放行，未通过时抛出 [BusinessException]。 */
fun <T> TandemPolicy<T>.enforce(subject: T) {
    evaluate(subject).requireAllowed()
}

/** 构造一条简单条件策略：满足 [predicate] 放行，否则返回稳定拒绝码 [code]。 */
fun <T> tandemPolicy(
    code: String,
    status: Int = 403,
    predicate: (T) -> Boolean,
): TandemPolicy<T> = TandemPolicy { subject ->
    if (predicate(subject)) PolicyDecision.Allow else PolicyDecision.Deny(code, status)
}

/** 将策略拒绝决策适配为标准 [BusinessError]。 */
private class PolicyBusinessError(
    override val code: String,
    override val status: Int,
) : BusinessError

private val policyCodePattern = Regex("[a-z][a-z0-9_]{0,63}")
