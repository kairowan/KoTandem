package io.kotandem.core.resilience

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: TokenBucketRateLimiter
 * Description: 进程内单机令牌桶限流器，按调用方拼接的键隔离桶并用注入时钟连续补充令牌。
 *
 * 桶满时相同键的新调用共享 [capacity] 的突发额度，消费后按 [refillPerSecond] 连续回补。
 * 空闲并回到满额的桶会在表规模较大时回收，避免过期键长期占用内存；不会自动扩大键空间。
 */
class TokenBucketRateLimiter(
    private val capacity: Int,
    private val refillPerSecond: Double,
    private val clock: TimeSource = TimeSource.Monotonic,
) : RateLimiter {
    init {
        require(capacity > 0) { "Invalid token bucket capacity" }
        require(refillPerSecond.isFinite() && refillPerSecond > 0.0) { "Invalid token refill rate" }
    }

    private val lock = Mutex()
    private val buckets = mutableMapOf<String, Bucket>()

    override suspend fun tryAcquire(key: String): RateLimitDecision {
        require(key.isNotEmpty()) { "Invalid rate limit key" }
        return lock.withLock {
            if (buckets.size > PRUNE_THRESHOLD) pruneFullBuckets()
            val now = clock.markNow()
            val bucket = buckets.getOrPut(key) { Bucket(capacity.toDouble(), now) }
            refill(bucket)
            if (bucket.tokens >= 1.0 - EPSILON) {
                bucket.tokens = (bucket.tokens - 1.0).coerceAtLeast(0.0)
                RateLimitDecision(true)
            } else {
                val waitSeconds = (1.0 - bucket.tokens) / refillPerSecond
                RateLimitDecision(false, waitSeconds.coerceAtMost(MAX_WAIT_SECONDS).seconds)
            }
        }
    }

    private fun refill(bucket: Bucket) {
        val elapsed = bucket.updated.elapsedNow()
        if (elapsed > Duration.ZERO) {
            val gained = elapsed.inWholeNanoseconds.toDouble() / NANOS_PER_SECOND * refillPerSecond
            bucket.tokens = (bucket.tokens + gained).coerceAtMost(capacity.toDouble())
            bucket.updated = clock.markNow()
        }
    }

    private fun pruneFullBuckets() {
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            val bucket = iterator.next().value
            refill(bucket)
            if (bucket.tokens >= capacity.toDouble()) iterator.remove()
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: Bucket
     * Description: 单键令牌桶的令牌数与上次补充时间。
     */
    private class Bucket(var tokens: Double, var updated: TimeMark)

    private companion object {
        const val PRUNE_THRESHOLD = 1024
        const val MAX_WAIT_SECONDS = 1.0e9
        const val EPSILON = 1e-9
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
