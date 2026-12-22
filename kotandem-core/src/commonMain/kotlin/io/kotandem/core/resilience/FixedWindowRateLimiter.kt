package io.kotandem.core.resilience

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: FixedWindowRateLimiter
 * Description: 进程内单机固定窗口限流器，按调用方拼接的键隔离窗口并在窗口到期后重置额度。
 *
 * 窗口从该键第一次成功占用额度开始计时，受限请求不会延长窗口；被拒绝时返回距窗口重置的估算等待时间。
 * 空闲并已到期的窗口会在表规模较大时回收，键空间仍由调用方约束为有界集合。
 */
class FixedWindowRateLimiter(
    private val limit: Int,
    private val window: Duration,
    private val clock: TimeSource = TimeSource.Monotonic,
) : RateLimiter {
    init {
        require(limit > 0) { "Invalid window limit" }
        require(window.isPositive() && window.isFinite()) { "Invalid window duration" }
    }

    private val lock = Mutex()
    private val windows = mutableMapOf<String, Window>()

    override suspend fun tryAcquire(key: String): RateLimitDecision {
        require(key.isNotEmpty()) { "Invalid rate limit key" }
        return lock.withLock {
            if (windows.size > PRUNE_THRESHOLD) pruneExpiredWindows()
            val now = clock.markNow()
            val current = windows.getOrPut(key) { Window(now, 0) }
            val elapsed = current.start.elapsedNow()
            if (elapsed >= window) {
                current.start = now
                current.used = 0
            }
            if (current.used < limit) {
                current.used++
                RateLimitDecision(true)
            } else {
                RateLimitDecision(false, (window - current.start.elapsedNow()).coerceAtLeast(Duration.ZERO))
            }
        }
    }

    private fun pruneExpiredWindows() {
        val iterator = windows.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.start.elapsedNow() >= window) iterator.remove()
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: Window
     * Description: 单键固定窗口的起点与已用额度。
     */
    private class Window(var start: TimeMark, var used: Int)

    private companion object {
        const val PRUNE_THRESHOLD = 1024
    }
}
