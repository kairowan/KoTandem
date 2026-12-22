package io.kotandem.core.resilience

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** 重试预算的只读快照，包含当前令牌、上限及累计允许/拒绝次数。 */
data class RetryBudgetSnapshot(
    val tokens: Double,
    val maxTokens: Double,
    val permittedRetries: Long,
    val rejectedRetries: Long,
)

/**
 * 以令牌桶限制重试放大：每次原始请求记录 [tokenRatio] 个令牌（不超过 [maxTokens]），
 * 每次重试尝试消耗 1 个令牌，令牌不足时拒绝且不消耗。默认起始令牌为 [maxTokens]。
 * 可选按注入时钟每秒补充 [refillPerSecond] 个令牌，用于空闲后恢复；测试可注入 [kotlin.time.TestTimeSource] 手动推进。
 * 所有读写串行化在实例内，不存在跨实例共享预算；调用方应在原始请求入口和每次重试前调用对应方法。
 */
class RetryBudget(
    private val maxTokens: Double = 100.0,
    private val tokenRatio: Double = 0.1,
    private val refillPerSecond: Double = 0.0,
    initialTokens: Double = maxTokens,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(maxTokens.isFinite() && maxTokens > 0.0) { "Invalid retry budget size" }
        require(tokenRatio.isFinite() && tokenRatio >= 0.0 && tokenRatio <= maxTokens) { "Invalid retry token ratio" }
        require(refillPerSecond.isFinite() && refillPerSecond >= 0.0) { "Invalid retry refill rate" }
        require(initialTokens.isFinite() && initialTokens in 0.0..maxTokens) { "Invalid initial retry tokens" }
    }

    private val lock = Mutex()
    private var tokens = initialTokens
    private var lastRefill: TimeMark = clock.markNow()
    private var permitted = 0L
    private var rejected = 0L

    /** 记录一次原始请求并补充 [tokenRatio] 个令牌，不超过上限。 */
    suspend fun recordRequest() {
        lock.withLock {
            refillLocked()
            tokens = (tokens + tokenRatio).coerceAtMost(maxTokens)
        }
    }

    /** 判定并记录一次重试：有至少一个令牌时消耗一个并返回 true，否则返回 false。 */
    suspend fun tryAcquireRetry(): Boolean = lock.withLock {
        refillLocked()
        if (tokens + EPSILON < 1.0) {
            rejected++
            false
        } else {
            tokens = (tokens - 1.0).coerceAtLeast(0.0)
            permitted++
            true
        }
    }

    /** 读取一致快照；读取前会按注入时钟结算可补充的令牌。 */
    suspend fun snapshot(): RetryBudgetSnapshot = lock.withLock {
        refillLocked()
        RetryBudgetSnapshot(tokens, maxTokens, permitted, rejected)
    }

    private fun refillLocked() {
        val now = clock.markNow()
        if (refillPerSecond > 0.0) {
            val elapsed = lastRefill.elapsedNow()
            val gained = elapsed.inWholeNanoseconds.toDouble() / NANOS_PER_SECOND * refillPerSecond
            if (gained > 0.0) tokens = (tokens + gained).coerceAtMost(maxTokens)
        }
        lastRefill = now
    }

    private companion object {
        /** 令牌计数使用 Double，比较时容忍累计浮点误差。 */
        const val EPSILON = 1e-9
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
