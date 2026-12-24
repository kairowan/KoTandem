package io.kotandem.app.client.repository

import io.kotandem.client.transport.ClientError
import io.kotandem.client.transport.ClientFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.feature.user.contract.dto.SessionTokens
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.InMemorySecureCredentialStore
import io.kotandem.offline.store.SecureCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun overlappingLoginPreservesWinnerAndRevokesSupersededSession() = runTest {
        val winner = SessionTokens(tokens.userId, "d".repeat(64), tokens.refreshToken)
        var revoked = false
        val failure = assertFailsWith<RpcFailure> {
            access().login({
                access().login({ winner }) {}
                tokens
            }) { revoked = it == tokens.accessToken }
        }
        assertEquals(RpcError.CONFLICT, failure.error)
        assertTrue(revoked)
        access().run { _, token -> assertTrue(token == winner.accessToken) }
    }

    @Test
    fun lateRejectionCannotSignOutANewerSession() = runTest {
        access().login({ tokens }) {}
        val replacement = SessionTokens(tokens.userId, "d".repeat(64), tokens.refreshToken)
        assertFailsWith<RpcFailure> {
            access().run { _, _ ->
                access().forget()
                access().login({ replacement }) {}
                throw RpcFailure(RpcError.UNAUTHENTICATED)
            }
        }
        access().run { _, token -> assertTrue(token == replacement.accessToken) }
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

    @Test
    fun refreshEnabledRotatesTokensAcrossAccessExpiryAndCoalescesConcurrentRefreshes() = runTest {
        val refreshed = SessionTokens(tokens.userId, "1".repeat(64), "2".repeat(64))
        val gate = CompletableDeferred<Unit>()
        var refreshCalls = 0
        val receivedRefreshTokens = mutableListOf<String>()
        val client = RememberedAccess(
            store = store,
            endpoint = "https://example.test:443",
            login = "alice",
            file = "/profiles",
            clock = { time },
            allowRefresh = true,
            refreshSession = { grant ->
                refreshCalls++
                receivedRefreshTokens += grant
                gate.await()
                refreshed
            },
        )
        client.login({ tokens }) {}
        val initialSession = assertNotNull(client.sessionId())

        // 访问令牌过期但仍在刷新有效期内，多个并发请求应合并为一次单飞刷新。
        time += 15 * 60_000L
        val seenTokens = coroutineScope {
            val jobs = List(5) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    client.run { subject, accessToken ->
                        assertEquals(tokens.userId, subject)
                        accessToken
                    }
                }
            }
            assertEquals(1, refreshCalls)
            gate.complete(Unit)
            jobs.awaitAll()
        }
        assertEquals(1, refreshCalls)
        assertEquals(listOf(tokens.refreshToken), receivedRefreshTokens)
        assertEquals(List(5) { refreshed.accessToken }, seenTokens)
        assertEquals(initialSession, client.sessionId())

        // 下一次访问过期应使用轮换后的刷新令牌，而非重放旧刷新令牌。
        val rotatedAgain = SessionTokens(tokens.userId, "3".repeat(64), "4".repeat(64))
        val secondClient = RememberedAccess(
            store = store,
            endpoint = "https://example.test:443",
            login = "alice",
            file = "/profiles",
            clock = { time },
            allowRefresh = true,
            refreshSession = { grant ->
                assertEquals(refreshed.refreshToken, grant)
                rotatedAgain
            },
        )
        time += 15 * 60_000L
        secondClient.run { _, accessToken ->
            assertEquals(rotatedAgain.accessToken, accessToken)
        }
        assertEquals(initialSession, secondClient.sessionId())
    }

    @Test
    fun localQueueSurvivesAccessExpiryWithoutRefreshingOffline() = runTest {
        var refreshes = 0
        val client = RememberedAccess(store, "https://example.test", "alice", "/profiles",
            allowRefresh = true, refreshSession = { refreshes++; error("Unexpected network") }, clock = { time })
        client.login({ tokens }) {}
        time += 15 * 60_000L
        val local = InMemoryLocalStore()
        client.withOfflineProfiles(local) { it.enqueue("Waiting") }
        client.withOfflineProfiles(local) { assertEquals("Waiting", it.outstanding().single().payload) }
        assertEquals(0, refreshes)
        time += 167 * 3_600_000L
        assertNull(client.sessionId())
    }

    @Test
    fun unknownRefreshOutcomeCannotReplaySingleUseGrant() = runTest {
        var attempts = 0
        val client = RememberedAccess(store, "https://example.test", "alice", "/profiles",
            allowRefresh = true, refreshSession = {
                attempts++
                throw ClientFailure(ClientError.SOCKET_TIMEOUT)
            }, clock = { time })
        client.login({ tokens }) {}
        time += 15 * 60_000L
        assertFailsWith<ClientFailure> { client.run { _, _ -> error("Unexpected request") } }
        assertMissing(client)
        assertEquals(1, attempts)
    }

    @Test
    fun reopeningAnInterruptedRotationCannotReplayTheGrant() = runTest {
        // 模拟进程终止，只保留发出刷新请求时已经落盘的状态。
        val recovered = InMemorySecureCredentialStore()
        val snapshot = object : SecureCredentialStore by store {
            override suspend fun put(account: String, credential: String) {
                store.put(account, credential)
                recovered.put(account, credential)
            }
        }
        val initial = RememberedAccess(store = snapshot, endpoint = "https://example.test", login = "alice",
            file = "/profiles", allowRefresh = true, refreshSession = { throw CancellationException() }, clock = { time })
        initial.login({ tokens }) {}
        time += 15 * 60_000L
        assertFailsWith<CancellationException> { initial.run { _, _ -> error("Unexpected request") } }
        val reopened = RememberedAccess(store = recovered, endpoint = "https://example.test", login = "alice",
            file = "/profiles", allowRefresh = true, refreshSession = { error("Grant replayed") }, clock = { time })
        assertMissing(reopened)
        assertNull(reopened.sessionId())
    }

    @Test
    fun cancelledRefreshCannotReuseAnUnconfirmedGrant() = runTest {
        val client = RememberedAccess(store, "https://example.test", "alice", "/profiles",
            allowRefresh = true, refreshSession = { throw CancellationException() }, clock = { time })
        client.login({ tokens }) {}
        time += 15 * 60_000L
        assertFailsWith<CancellationException> { client.run { _, _ -> error("Unexpected request") } }
        assertMissing(client)
    }

    @Test
    fun businessCallbackIsNeverReplayedOnAuthenticationFailure() = runTest {
        val client = RememberedAccess(store, "https://example.test", "alice", "/profiles", allowRefresh = true,
            refreshSession = { SessionTokens(tokens.userId, "5".repeat(64), "6".repeat(64)) }, clock = { time })
        client.login({ tokens }) {}
        var calls = 0
        assertFailsWith<RpcFailure> {
            client.run { _, _ ->
                calls++
                throw RpcFailure(RpcError.UNAUTHENTICATED)
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun refreshHandlesServerRejectionAndPreservesSessionOnTransientNetworkFailure() = runTest {
        val rotated = SessionTokens(tokens.userId, "5".repeat(64), "6".repeat(64))
        var failNetwork = true
        var rejectRefresh = false
        val client = RememberedAccess(
            store = store,
            endpoint = "https://example.test:443",
            login = "alice",
            file = "/profiles",
            clock = { time },
            allowRefresh = true,
            refreshSession = { grant ->
                when {
                    failNetwork -> throw ClientFailure(ClientError.CONNECT_TIMEOUT)
                    rejectRefresh -> throw RpcFailure(RpcError.UNAUTHENTICATED)
                    else -> {
                        assertEquals(tokens.refreshToken, grant)
                        rotated
                    }
                }
            },
        )
        client.login({ tokens }) {}

        // 服务端提前返回 UNAUTHENTICATED，刷新在建连阶段超时时应保留刷新令牌，恢复网络后自动续期成功。
        assertFailsWith<ClientFailure> {
            client.runRetryable { _, _ -> throw RpcFailure(RpcError.UNAUTHENTICATED) }
        }
        assertNotNull(client.sessionId())

        failNetwork = false
        var attempts = 0
        val result = client.runRetryable { _, accessToken ->
            attempts++
            if (accessToken == tokens.accessToken) throw RpcFailure(RpcError.UNAUTHENTICATED)
            accessToken
        }
        assertEquals(2, attempts)
        assertEquals(rotated.accessToken, result)

        // 刷新令牌被服务端撤销或过期时，应清理本地会话并要求重新登录。
        rejectRefresh = true
        time += 15 * 60_000L
        val authError = assertFailsWith<RpcFailure> {
            client.runRetryable { _, _ -> error("Should not run") }
        }
        assertEquals(RpcError.UNAUTHENTICATED, authError.error)
        assertNull(client.sessionId())

        // 重新登录后会话标识改变，便于后台任务识别旧会话并跳过。
        client.login({ tokens }) {}
        val reloginSession = assertNotNull(client.sessionId())
        client.forget()
        client.login({ rotated }) {}
        client.forgetSession(reloginSession)
        assertNotEquals(reloginSession, assertNotNull(client.sessionId()))
    }
}
