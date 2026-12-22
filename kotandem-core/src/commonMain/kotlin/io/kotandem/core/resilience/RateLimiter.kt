package io.kotandem.core.resilience

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** 一次限流判定；被拒绝时 [retryAfter] 是单机估算的最短再次尝试等待时间。 */
data class RateLimitDecision(val allowed: Boolean, val retryAfter: Duration = Duration.ZERO)

/**
 * 与传输无关的限流端口。key 由调用方拼接服务、方法、用户、租户或自定义维度，
 * 实现只按原值隔离、不解析也不记录键；默认实现是进程内单机限流，不共享跨实例额度。
 * 键的基数由调用方约束为有界集合，不能直接放入无限增长的原始输入。
 */
interface RateLimiter {
    /** 立即尝试取得一次许可，不挂起等待；拒绝时返回建议等待时间。 */
    suspend fun tryAcquire(key: String): RateLimitDecision

    /**
     * 在 [timeout] 内等待一次许可，[timeout] 为 0 时等价于 [tryAcquire]。
     * 等待期间被取消会直接抛出取消，不消耗许可；超时返回拒绝。
     */
    suspend fun acquire(key: String, timeout: Duration): RateLimitDecision {
        require(timeout >= Duration.ZERO && timeout.isFinite()) { "Invalid rate limit timeout" }
        var decision = tryAcquire(key)
        if (decision.allowed || timeout == Duration.ZERO) return decision
        val permitted = withTimeoutOrNull(timeout) {
            while (!decision.allowed) {
                delay(decision.retryAfter.takeIf { it > Duration.ZERO } ?: 1.milliseconds)
                decision = tryAcquire(key)
            }
            true
        }
        return if (permitted == true) decision else RateLimitDecision(false, decision.retryAfter)
    }
}
