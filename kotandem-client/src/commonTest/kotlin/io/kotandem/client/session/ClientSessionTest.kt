package io.kotandem.client.session

import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: ClientSessionTest
 * Description: 验证会话按需轮换、身份绑定和一次性刷新令牌的失效边界。
 */
class ClientSessionTest {
    private val initial = SessionCredentials("u", "a", "r")

    @Test
    fun rotatesBothTokensAndClearsLocally() = runTest {
        val time = TestTimeSource()
        val session = ClientSession(initial, clock = time) { SessionCredentials("u", "a$it", "r$it") }
        assertEquals("a", session.accessToken())
        time += 14.minutes
        assertEquals("ar", session.accessToken())
        assertEquals("ar", session.accessToken("a"))
        assertEquals("arr", session.accessToken("ar"))
        session.clear()
        assertFailsWith<RpcFailure> { session.accessToken() }
    }

    @Test
    fun cancelledOrInvalidExchangeCannotReuseGrant() = runTest {
        val sent = CompletableDeferred<Unit>()
        val session = ClientSession(initial) {
            sent.complete(Unit)
            awaitCancellation()
        }
        val task = launch { session.accessToken("a") }
        sent.await()
        task.cancelAndJoin()
        assertFailsWith<RpcFailure> { session.accessToken() }
        val switched = ClientSession(initial) { SessionCredentials("other", "b", "s") }
        assertFailsWith<RpcFailure> { switched.accessToken("a") }
        assertFailsWith<RpcFailure> { switched.accessToken() }
    }
}
