package io.kotandem.declarative.runtime

import io.kotandem.core.resilience.FixedWindowRateLimiter
import io.kotandem.core.resilience.RateLimitDecision
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/** 接收方法组合键与窗口参数并返回一次限流判定，入口可替换为共享计数实现。 */
fun interface RateLimitBackend {
    /** 立即尝试取得一次许可；拒绝时返回的建议等待时间由调用方决定是否使用。 */
    suspend fun tryAcquire(key: String, requests: Int, periodSeconds: Int): RateLimitDecision
}

/** 进程内固定窗口后端，每个窗口参数组合复用一个 core 限流器，不与其它实例共享额度。 */
class InMemoryRateLimitBackend : RateLimitBackend {
    private val lock = Mutex()
    private val limiters = mutableMapOf<Pair<Int, Int>, FixedWindowRateLimiter>()

    override suspend fun tryAcquire(key: String, requests: Int, periodSeconds: Int): RateLimitDecision {
        require(requests > 0 && periodSeconds > 0) { "Invalid declarative rate limit" }
        val limiter = lock.withLock {
            limiters.getOrPut(requests to periodSeconds) {
                FixedWindowRateLimiter(requests, periodSeconds.seconds)
            }
        }
        return limiter.tryAcquire(key)
    }
}
