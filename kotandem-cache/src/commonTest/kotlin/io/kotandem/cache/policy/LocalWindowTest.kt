package io.kotandem.cache.policy

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: LocalWindowTest
 * Description: 检查两个额度同时生效，拒绝不扣费且固定窗口按时重置。
 */
class LocalWindowTest {
    @Test
    fun enforcesBothLimitsWithoutExtendingTheWindow() = runTest {
        val clock = TestTimeSource()
        val window = LocalWindow(clock)
        val policy = WindowPolicy(60, 2, 1)
        clock += 10.seconds
        assertTrue(window.acquire("a", policy))
        clock += 59.seconds
        assertFalse(window.acquire("a", policy))
        assertTrue(window.acquire("b", policy))
        assertFalse(window.acquire("c", policy))
        clock += 1.seconds
        assertTrue(window.acquire("a", policy))
    }
}
