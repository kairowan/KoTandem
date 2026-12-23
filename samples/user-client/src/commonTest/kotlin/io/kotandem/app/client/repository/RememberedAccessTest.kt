package io.kotandem.app.client.repository

import io.kotandem.client.transport.ClientError
import io.kotandem.client.transport.ClientFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.offline.store.InMemorySecureCredentialStore
import io.kotandem.offline.store.SecureCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: RememberedAccessTest
 * Description: 验证短期身份隔离、时钟边界、拒绝后失效和凭证保存失败时的会话清理。
 */
class RememberedAccessTest {
    private val store = InMemorySecureCredentialStore()
    private val tokens = SessionTokens("a".repeat(64), "b".repeat(64), "c".repeat(64))
    private var time = 10_000L

    private fun access(
        endpoint: String = "https://example.test:443",
        login: String = "alice",
        file: String = "/profiles",
        credentials: SecureCredentialStore = store,
    ) = RememberedAccess(credentials, endpoint, login, file) { time }

    private suspend fun assertMissing(access: RememberedAccess) {
        val failure = assertFailsWith<RpcFailure> { access.run { _, _ -> error("Unexpected access") } }
        assertEquals(RpcError.UNAUTHENTICATED, failure.error)
    }

    @Test
    fun accessOnlyAndScopeBound() = runTest {
        val recorder = object : SecureCredentialStore by store {
            override suspend fun put(account: String, credential: String) {
                assertFalse(tokens.refreshToken in credential)
                assertFalse(tokens.accessToken in account)
                store.put(account, credential)
            }
        }
        access(credentials = recorder).login({ tokens }) {}
        assertMissing(access(endpoint = "https://other.test:443"))
        assertMissing(access(login = "bob"))
        assertMissing(access(file = "/other"))
        assertFailsWith<ClientFailure> { access().run { _, _ -> throw ClientFailure(ClientError.NETWORK) } }
        access().run { subject, token ->
            assertTrue(subject == tokens.userId && token == tokens.accessToken)
        }
        assertFailsWith<RpcFailure> { access().run { _, _ -> throw RpcFailure(RpcError.UNAUTHENTICATED) } }
        assertMissing(access())
    }

    @Test
    fun expiryAndClockRollbackRequireNewLogin() = runTest {
        access().login({ tokens }) {}
        time += 14 * 60_000 - 1
        access().run { _, _ -> }
        time++
        assertMissing(access())
        access().login({ tokens }) {}
        time--
        assertMissing(access())
        time++
        assertMissing(access())
    }

    @Test
    fun cancellationAfterPersistRevokesSessionAndRemovesLocalRecord() = runTest {
        val cancelled = object : SecureCredentialStore by store {
            override suspend fun put(account: String, credential: String) {
                store.put(account, credential)
                throw CancellationException()
            }
        }
        var revoked = false
        assertFailsWith<CancellationException> {
            access(credentials = cancelled).login({ tokens }) { revoked = it == tokens.accessToken }
        }
        assertTrue(revoked)
        assertMissing(access())
    }
}
