package @pkg@.mobile.ui

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Project Name: KoTandem
 * Class Name: GreetingStateTest
 * Description: 验证请求互斥、取消恢复以及面向用户的安全错误提示。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GreetingStateTest {
    @Test
    fun validatesTheSubmittedToken() = runTest {
        val state = GreetingState(this)
        fun enter(value: String) = state.input.edit { replace(0, length, value) }

        enter("a".repeat(31))
        assertFalse(state.canSubmit)
        enter("  " + "b".repeat(32) + "  ")
        assertTrue(state.canSubmit)
        assertEquals("b".repeat(32), state.token)
        enter("x".repeat(32) + "!")
        assertFalse(state.canSubmit)
        enter("c".repeat(129))
        assertFalse(state.canSubmit)
    }

    @Test
    fun ignoresRepeatedClicksAndRetainsResultOnCancellation() = runTest {
        val state = GreetingState(this)
        state.submit { "Hello!" }
        state.submit { fail("Duplicate request") }
        assertTrue(state.busy)
        testScheduler.runCurrent()
        assertEquals("Hello!", state.message)
        state.submit { throw CancellationException() }
        testScheduler.runCurrent()
        assertFalse(state.busy)
        assertEquals("Hello!", state.message)
    }

    @Test
    fun distinguishesAuthenticationFromTemporaryFailure() = runTest {
        val state = GreetingState(this)
        state.submit { throw RpcFailure(RpcError.UNAUTHENTICATED) }
        testScheduler.runCurrent()
        assertTrue("KOTANDEM_TOKEN" in state.message)
        state.submit { throw RpcFailure(RpcError.UNAVAILABLE) }
        testScheduler.runCurrent()
        assertTrue("retry" in state.message)
        state.submit { error("private detail") }
        testScheduler.runCurrent()
        assertFalse("private detail" in state.message)
        assertFalse(state.busy)
    }
}
