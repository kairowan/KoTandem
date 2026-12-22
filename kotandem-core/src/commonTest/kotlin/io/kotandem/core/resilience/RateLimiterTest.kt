package io.kotandem.core.resilience

import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: RateLimiterTest
 * Description: 验证令牌桶和固定窗口限流器的按 key 隔离、时钟推进、等待成功与超时拒绝。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RateLimiterTest {
    @Test
    fun tokenBucketAllowsBurstRefillsByClockAndIsolatesKeys() = runTest {
        val clock = TestTimeSource()
        val limiter = TokenBucketRateLimiter(capacity = 2, refillPerSecond = 1.0, clock = clock)
        assertTrue(limiter.tryAcquire("svc").allowed)
        assertTrue(limiter.tryAcquire("svc").allowed)
        val denied = limiter.tryAcquire("svc")
        assertFalse(denied.allowed)
        assertEquals(1.seconds, denied.retryAfter)
        assertTrue(limiter.tryAcquire("other").allowed)
        clock += 999.milliseconds
        assertFalse(limiter.tryAcquire("svc").allowed)
        clock += 1.milliseconds
        assertTrue(limiter.tryAcquire("svc").allowed)
    }

    @Test
    fun acquireWaitsForRefillUsingInjectedClock() = runTest {
        val clock = TestTimeSource()
        val limiter = TokenBucketRateLimiter(capacity = 1, refillPerSecond = 1.0, clock = clock)
        assertTrue(limiter.tryAcquire("a").allowed)
        val waiting = async { limiter.acquire("a", 2.seconds) }
        testScheduler.runCurrent()
        clock += 1.seconds
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        val decision = waiting.await()
        assertTrue(decision.allowed)
        assertFalse(limiter.tryAcquire("a").allowed)
    }

    @Test
    fun acquireTimeoutRejectsWhenNoPermitArrives() = runTest {
        val clock = TestTimeSource()
        val limiter = TokenBucketRateLimiter(capacity = 1, refillPerSecond = 0.001, clock = clock)
        assertTrue(limiter.tryAcquire("a").allowed)
        val rejected = limiter.acquire("a", 100.milliseconds)
        assertFalse(rejected.allowed)
        assertTrue(rejected.retryAfter > Duration.ZERO)
        assertFalse(limiter.acquire("a", Duration.ZERO).allowed)
    }

    @Test
    fun fixedWindowEnforcesLimitPerKeyAndResetsAfterWindow() = runTest {
        val clock = TestTimeSource()
        val limiter = FixedWindowRateLimiter(limit = 2, window = 1.seconds, clock = clock)
        assertTrue(limiter.tryAcquire("a").allowed)
        assertTrue(limiter.tryAcquire("a").allowed)
        val denied = limiter.tryAcquire("a")
        assertFalse(denied.allowed)
        assertEquals(1.seconds, denied.retryAfter)
        assertTrue(limiter.tryAcquire("b").allowed)
        clock += 900.milliseconds
        assertFalse(limiter.tryAcquire("a").allowed)
        clock += 100.milliseconds
        assertTrue(limiter.tryAcquire("a").allowed)
        assertTrue(limiter.tryAcquire("a").allowed)
        assertFalse(limiter.tryAcquire("a").allowed)
    }

    @Test
    fun invalidLimiterConfigurationAndKeysAreRejected() = runTest {
        assertFailsWith<IllegalArgumentException> { TokenBucketRateLimiter(capacity = 0, refillPerSecond = 1.0) }
        assertFailsWith<IllegalArgumentException> { TokenBucketRateLimiter(capacity = 1, refillPerSecond = 0.0) }
        assertFailsWith<IllegalArgumentException> { FixedWindowRateLimiter(limit = 0, window = 1.seconds) }
        assertFailsWith<IllegalArgumentException> { FixedWindowRateLimiter(limit = 1, window = Duration.ZERO) }
        val limiter = FixedWindowRateLimiter(limit = 1, window = 1.seconds)
        assertFailsWith<IllegalArgumentException> { limiter.tryAcquire("") }
    }
}
