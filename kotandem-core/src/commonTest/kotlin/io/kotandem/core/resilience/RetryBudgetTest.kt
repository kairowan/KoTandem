package io.kotandem.core.resilience

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: RetryBudgetTest
 * Description: 验证重试令牌桶的比例补充、上限、消耗、时钟推进与计数快照。
 */
class RetryBudgetTest {
    @Test
    fun requestsReplenishTokensAndRetriesConsumeThem() = runTest {
        val budget = RetryBudget(maxTokens = 3.0, tokenRatio = 0.5, initialTokens = 1.0)
        assertTrue(budget.tryAcquireRetry())
        assertFalse(budget.tryAcquireRetry())
        budget.recordRequest()
        budget.recordRequest()
        assertTrue(budget.tryAcquireRetry())
        val snapshot = budget.snapshot()
        assertEquals(0.0, snapshot.tokens)
        assertEquals(3.0, snapshot.maxTokens)
        assertEquals(2L, snapshot.permittedRetries)
        assertEquals(1L, snapshot.rejectedRetries)
    }

    @Test
    fun replenishmentIsCappedAtMaxTokens() = runTest {
        val budget = RetryBudget(maxTokens = 2.0, tokenRatio = 1.0, initialTokens = 0.0)
        assertFalse(budget.tryAcquireRetry())
        budget.recordRequest()
        assertTrue(budget.tryAcquireRetry())
        repeat(5) { budget.recordRequest() }
        assertEquals(2.0, budget.snapshot().tokens)
        assertTrue(budget.tryAcquireRetry())
        assertTrue(budget.tryAcquireRetry())
        assertFalse(budget.tryAcquireRetry())
    }

    @Test
    fun timeRefillUsesInjectedClockAndCanBeManuallyAdvanced() = runTest {
        val clock = TestTimeSource()
        val budget = RetryBudget(
            maxTokens = 2.0,
            tokenRatio = 0.0,
            refillPerSecond = 1.0,
            initialTokens = 0.0,
            clock = clock,
        )
        assertFalse(budget.tryAcquireRetry())
        clock += 500.milliseconds
        assertFalse(budget.tryAcquireRetry())
        clock += 500.milliseconds
        assertTrue(budget.tryAcquireRetry())
        assertFalse(budget.tryAcquireRetry())
        clock += 5.seconds
        assertEquals(2.0, budget.snapshot().tokens)
    }

    @Test
    fun invalidBudgetConfigurationIsRejected() {
        assertFailsWith<IllegalArgumentException> { RetryBudget(maxTokens = 0.0) }
        assertFailsWith<IllegalArgumentException> { RetryBudget(tokenRatio = -0.1) }
        assertFailsWith<IllegalArgumentException> { RetryBudget(refillPerSecond = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { RetryBudget(maxTokens = 5.0, initialTokens = 10.0) }
    }
}
