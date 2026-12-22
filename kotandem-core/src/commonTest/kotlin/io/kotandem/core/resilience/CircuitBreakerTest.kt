package io.kotandem.core.resilience

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: CircuitBreakerTest
 * Description: 验证熔断状态机、阈值、恢复探测并发、忽略结果、取消和按键隔离。
 */
class CircuitBreakerTest {
    @Test
    fun opensAfterThresholdAndRecoversThroughHalfOpenProbe() = runTest {
        val clock = TestTimeSource()
        val changes = mutableListOf<Pair<CircuitState, CircuitState>>()
        val breaker = CircuitBreaker(
            name = "db",
            config = CircuitBreakerConfig(failureThreshold = 2, recoveryTimeout = 10.seconds, halfOpenRequests = 1),
            clock = clock,
            observer = CircuitStateObserver { changes += it.from to it.to },
        )
        assertFailsWith<IllegalStateException> { breaker.execute { error("first") } }
        assertEquals(CircuitState.CLOSED, breaker.state())
        assertFailsWith<IllegalStateException> { breaker.execute { error("second") } }
        assertEquals(CircuitState.OPEN, breaker.state())
        val rejected = assertFailsWith<CircuitOpenException> { breaker.execute { "never" } }
        assertTrue((rejected.retryAfter ?: Duration.ZERO) > Duration.ZERO)
        clock += 9.seconds
        assertFailsWith<CircuitOpenException> { breaker.execute { "still open" } }
        clock += 1.seconds
        assertEquals("ok", breaker.execute { "ok" })
        assertEquals(CircuitState.CLOSED, breaker.state())
        assertEquals(
            listOf(
                CircuitState.CLOSED to CircuitState.OPEN,
                CircuitState.OPEN to CircuitState.HALF_OPEN,
                CircuitState.HALF_OPEN to CircuitState.CLOSED,
            ),
            changes,
        )
    }

    @Test
    fun halfOpenLimitsTrialsAndFailedProbeReopensWithFreshTimer() = runTest {
        val clock = TestTimeSource()
        val breaker = CircuitBreaker(
            name = "svc",
            config = CircuitBreakerConfig(failureThreshold = 1, recoveryTimeout = 5.seconds, halfOpenRequests = 2),
            clock = clock,
        )
        assertFailsWith<IllegalStateException> { breaker.execute { error("open") } }
        clock += 5.seconds

        val started = Channel<Int>(2)
        val firstResult = CompletableDeferred<String>()
        val secondResult = CompletableDeferred<String>()
        val first = async {
            breaker.execute(classify = { CircuitOutcome.FAILURE }) {
                started.send(1)
                firstResult.await()
            }
        }
        val second = async { breaker.execute { started.send(2); secondResult.await() } }
        assertEquals(1, started.receive())
        assertEquals(2, started.receive())
        assertFailsWith<CircuitOpenException> { breaker.execute { "full" } }
        assertEquals(CircuitState.HALF_OPEN, breaker.state())

        firstResult.complete("probe failed")
        assertEquals("probe failed", first.await())
        assertEquals(CircuitState.OPEN, breaker.state())

        secondResult.complete("late success")
        second.await()
        assertEquals(CircuitState.OPEN, breaker.state())

        clock += 5.seconds
        assertEquals("recovered", breaker.execute { "recovered" })
        assertEquals(CircuitState.CLOSED, breaker.state())
    }

    @Test
    fun ignoredOutcomeNeitherOpensNorClosesAndReleasesHalfOpenSlot() = runTest {
        val clock = TestTimeSource()
        val breaker = CircuitBreaker(
            name = "svc",
            config = CircuitBreakerConfig(failureThreshold = 1, recoveryTimeout = 1.seconds, halfOpenRequests = 1),
            clock = clock,
        )
        assertFailsWith<IllegalStateException> { breaker.execute { error("open") } }
        clock += 1.seconds
        assertEquals("ignored", breaker.execute(classify = { CircuitOutcome.IGNORE }) { "ignored" })
        assertEquals(CircuitState.HALF_OPEN, breaker.state())
        assertEquals("ok", breaker.execute { "ok" })
        assertEquals(CircuitState.CLOSED, breaker.state())
    }

    @Test
    fun classifiedResultsDriveFailuresAndSuccessResetsThem() = runTest {
        val clock = TestTimeSource()
        val breaker = CircuitBreaker(
            name = "svc",
            config = CircuitBreakerConfig(failureThreshold = 2, recoveryTimeout = 1.seconds),
            clock = clock,
        )
        val classify: (String) -> CircuitOutcome = { value ->
            when (value) {
                "fail" -> CircuitOutcome.FAILURE
                "ignore" -> CircuitOutcome.IGNORE
                else -> CircuitOutcome.SUCCESS
            }
        }
        breaker.execute(classify) { "fail" }
        breaker.execute(classify) { "ignore" }
        breaker.execute(classify) { "ok" }
        breaker.execute(classify) { "fail" }
        breaker.execute(classify) { "ignore" }
        assertEquals(CircuitState.CLOSED, breaker.state())
        breaker.execute(classify) { "fail" }
        assertEquals(CircuitState.OPEN, breaker.state())
    }

    @Test
    fun cancellationIsIgnoredAndDoesNotLeakState() = runTest {
        val breaker = CircuitBreaker("svc", CircuitBreakerConfig(failureThreshold = 1))
        val started = CompletableDeferred<Unit>()
        val job = launch {
            breaker.execute {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(CircuitState.CLOSED, breaker.state())
        assertEquals("ok", breaker.execute { "ok" })
    }

    @Test
    fun registryIsolatesKeysAndUsesSharedConfiguration() = runTest {
        val clock = TestTimeSource()
        val registry = CircuitBreakerRegistry(
            config = CircuitBreakerConfig(failureThreshold = 1, recoveryTimeout = 1.seconds),
            clock = clock,
        )
        assertFailsWith<IllegalStateException> { registry.execute("a") { error("open a") } }
        assertEquals(CircuitState.OPEN, registry.breaker("a").state())
        assertEquals(CircuitState.CLOSED, registry.breaker("b").state())
        assertEquals("b", registry.execute("b") { "b" })
        assertEquals(CircuitState.OPEN, registry.breaker("a").state())
    }

    @Test
    fun observerFailureDoesNotBreakTheTransition() = runTest {
        val breaker = CircuitBreaker(
            name = "svc",
            config = CircuitBreakerConfig(failureThreshold = 1),
            observer = CircuitStateObserver { error("observer failed") },
        )
        assertFailsWith<IllegalStateException> { breaker.execute { error("open") } }
        assertEquals(CircuitState.OPEN, breaker.state())
    }

    @Test
    fun concurrentFailuresAreCountedExactlyOnce() = runTest {
        val breaker = CircuitBreaker("svc", CircuitBreakerConfig(failureThreshold = 100))
        withContext(Dispatchers.Default) {
            coroutineScope {
                repeat(100) {
                    launch {
                        runCatching { breaker.execute { error("fail") } }
                    }
                }
            }
        }
        assertEquals(CircuitState.OPEN, breaker.state())
    }
}
