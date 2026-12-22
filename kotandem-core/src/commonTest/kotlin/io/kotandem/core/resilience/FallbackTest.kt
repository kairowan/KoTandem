package io.kotandem.core.resilience

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: FallbackTest
 * Description: 验证降级 helper 对失败、局部超时、真正取消及熔断拒绝的处理语义。
 */
class FallbackTest {
    @Test
    fun fallbackRecoversFailuresAndPreservesOriginalAsSuppressed() = runTest {
        assertEquals("ok", withFallback({ "fallback" }) { "ok" })
        assertEquals("recovered", withFallback({ "recovered" }) { error("boom") })
        val original = IllegalStateException("original")
        val secondary = assertFailsWith<IllegalArgumentException> {
            withFallback({ throw IllegalArgumentException("fallback") }) { throw original }
        }
        assertEquals(listOf(original), secondary.suppressedExceptions)
        assertEquals("fallback", withFallback({ "fallback" }) {
            withTimeout(10.milliseconds) {
                delay(1.seconds)
                "never"
            }
        })
    }

    @Test
    fun fallbackIsSkippedForRealCancellation() = runTest {
        val started = CompletableDeferred<Unit>()
        val job = launch {
            withFallback({ error("fallback must not run") }) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
    }

    @Test
    fun circuitRejectionAndFailureBothReachFallbackWithoutChangingState() = runTest {
        val breaker = CircuitBreaker("svc", CircuitBreakerConfig(failureThreshold = 1))
        assertEquals("fallback", breaker.executeOrFallback(fallback = { "fallback" }) { error("boom") })
        assertEquals(CircuitState.OPEN, breaker.state())
        assertEquals("fallback", breaker.executeOrFallback(fallback = { "fallback" }) { "unreachable" })
        assertEquals(CircuitState.OPEN, breaker.state())
        assertFailsWith<CircuitOpenException> { breaker.execute { "unreachable" } }
    }
}
