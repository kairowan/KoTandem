package io.kotandem.app.client.repository

import io.kotandem.client.transport.ClientError
import io.kotandem.client.transport.ClientFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.offline.queue.MutationState
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OfflineProfilesTest
 * Description: 验证跨实例恢复、身份隔离、回退边界、队列顺序与订阅缓存的版本匹配。
 */
class OfflineProfilesTest {
    private val store = InMemoryLocalStore()
    private val ada = UserDto("1", "Ada")
    private var now = 1_000L

    private fun profiles(
        endpoint: String = "https://first",
        accounts: Boolean = true,
        subject: String = ada.id,
        fetch: suspend () -> UserDto = { throw ClientFailure(ClientError.NETWORK) },
        rename: suspend (UpdateUserRequest, String, Long) -> UserDto = { _, _, _ -> error("unexpected write") },
        subscribe: (Long?) -> Flow<Change<UserDto>> = { error("unexpected watch") },
    ) = OfflineProfiles(store, endpoint, accounts, subject, { io.kotandem.feature.user.contract.dto.ProfileSnapshot(fetch(), 8) }, rename, subscribe) { now }

    @Test
    fun onlyTransientTransportErrorsCanReadTheSameAccountsCache() = runTest {
        val first = profiles(fetch = { ada })
        first.get()
        first.enqueue("Ada Lovelace")
        assertEquals(ada, profiles().get())
        for (other in listOf(profiles("https://other"), profiles(accounts = false), profiles(subject = "2"))) {
            assertFailsWith<ClientFailure> { other.get() }
            assertTrue(other.outstanding().isEmpty())
        }
        assertFailsWith<CancellationException> { profiles(fetch = { throw CancellationException() }).get() }
        assertFailsWith<ClientFailure> { profiles(fetch = { throw ClientFailure(ClientError.SERIALIZATION) }).get() }
        assertFailsWith<RpcFailure> { profiles(fetch = { throw RpcFailure(RpcError.FORBIDDEN) }).get() }
        assertFailsWith<ClientFailure> { profiles().get() }
        assertEquals(1, profiles().outstanding().size)
    }

    @Test
    fun retriesInOrderWithOriginalKeysAndReadsAuthoritativeValueAfterReplay() = runTest {
        val queue = profiles()
        assertFailsWith<RpcFailure> { queue.enqueue("  ") }
        profiles(fetch = { ada }).get()
        queue.enqueue("One")
        queue.enqueue("Two")
        val keys = queue.outstanding().map { it.idempotencyKey }
        val sent = mutableListOf<String>()
        assertFailsWith<ClientFailure> {
            profiles(rename = { _, key, _ ->
                sent += key
                throw ClientFailure(ClientError.SOCKET_TIMEOUT)
            }).flush()
        }
        assertEquals(listOf(1, 0), queue.outstanding().map { it.attempts })
        val replay = profiles(fetch = { ada }, rename = { request, key, _ ->
            sent += key
            UserDto(ada.id, request.username)
        })
        assertEquals(ada, replay.flush())
        assertEquals(listOf(keys.first()) + keys, sent)
        assertTrue(queue.outstanding().isEmpty())
        assertEquals(ada, profiles().get())
    }

    @Test
    fun cancelledWriteCannotBeResubmittedBeyondTheDeduplicationWindow() = runTest {
        val queue = profiles(rename = { _, _, _ -> throw CancellationException() })
        profiles(fetch = { ada }).get()
        queue.enqueue("One")
        val id = queue.outstanding().single().id
        assertFailsWith<CancellationException> { queue.flush() }
        assertFalse(queue.discardBlocked(id))
        now += 86_400_000
        assertEquals(RpcError.CONFLICT, assertFailsWith<RpcFailure> { profiles().flush() }.error)
        assertEquals(MutationState.CONFLICT, queue.outstanding().single().state)
        assertTrue(queue.discardBlocked(id))
    }

    @Test
    fun retryWindowStartsAtFirstSubmissionAndLimitsPreserveEarlierWrites() = runTest {
        val queue = profiles(rename = { _, _, _ -> throw ClientFailure(ClientError.NETWORK) })
        profiles(fetch = { ada }).get()
        queue.enqueue("One")
        now += 86_400_000
        assertFailsWith<ClientFailure> { queue.flush() }
        assertEquals(now, profiles().outstanding().single().firstAttemptAt)
        assertEquals(ada, profiles(fetch = { ada }, rename = { _, _, _ -> ada }).flush())
        val limited = io.kotandem.offline.queue.OfflineWriteQueue(store, maxEntries = 2, maxPayloadBytes = 4)
        limited.enqueue("a", "op", "中", "1")
        assertFailsWith<io.kotandem.offline.queue.QueueCapacityExceeded> { limited.enqueue("a", "op", "中", "2") }
        limited.enqueue("a", "op", "x", "2")
        assertFailsWith<io.kotandem.offline.queue.QueueCapacityExceeded> { limited.enqueue("a", "op", "", "3") }
        assertEquals(listOf("中", "x"), limited.all("a").map { it.payload })
    }

    @Test
    fun discardedPredecessorCannotMakeTheNextWriteMatchAnotherDevicesVersion() = runTest {
        val repo = profiles(fetch = { ada }, rename = { _, _, _ -> throw RpcFailure(RpcError.CONFLICT) })
        repo.get()
        repo.enqueue("One")
        repo.enqueue("Two")
        assertFailsWith<RpcFailure> { repo.flush() }
        val first = repo.outstanding().first()
        assertTrue(repo.discardBlocked(first.id))
        assertEquals(MutationState.CONFLICT, repo.outstanding().single().state)
        assertFailsWith<RpcFailure> { profiles().flush() }
    }

    @Test
    fun stoppingForegroundSyncDuringBackoffKeepsTheWrite() = runTest {
        val repo = profiles(fetch = { ada }, rename = { _, _, _ -> throw ClientFailure(ClientError.NETWORK) })
        repo.get()
        repo.enqueue("One")
        val worker = ProfileSync(repo)
        val job = launch { worker.run(flowOf(true)) }
        worker.state.first { it.phase == SyncPhase.RETRY }
        job.cancelAndJoin()
        assertEquals(SyncPhase.PAUSED, worker.state.value.phase)
        assertEquals(1, repo.outstanding().single().attempts)
        assertFailsWith<RpcFailure> { profiles(fetch = { throw RpcFailure(RpcError.FORBIDDEN) }).latest() }
        assertEquals(null, repo.cached())
    }

    @Test
    fun automaticRetryStopsAtAuthFailureAndCanResume() = runTest {
        var calls = 0
        val repo = profiles(fetch = { ada }, rename = { _, _, _ ->
            when (++calls) {
                1 -> throw ClientFailure(ClientError.NETWORK)
                2 -> throw RpcFailure(RpcError.UNAUTHENTICATED)
                else -> ada
            }
        })
        repo.get()
        repo.enqueue("One")
        val worker = ProfileSync(repo)
        assertFailsWith<RpcFailure> { worker.drain() }
        assertEquals(SyncPhase.AUTH_REQUIRED, worker.state.value.phase)
        assertEquals(1, worker.state.value.pending)
        worker.drain()
        assertEquals(SyncPhase.IDLE, worker.state.value.phase)
        assertTrue(repo.outstanding().isEmpty())
    }

    @Test
    fun resumesOnlyWithMatchingCacheAndCursor() = runTest {
        val positions = mutableListOf<Long?>()
        fun watch() = profiles(subscribe = { after ->
            positions += after
            flowOf(Change(after?.plus(1) ?: 8, ada, snapshot = after == null))
        }).watch()
        assertEquals(ada, watch().first())
        assertEquals(ada, profiles().get())
        profiles(fetch = { ada }).get()
        watch().first()
        profiles(fetch = { UserDto("1", "Changed") }).get()
        watch().first()
        now += 86_400_000
        assertFailsWith<ClientFailure> { profiles().get() }
        watch().first()
        assertEquals(listOf<Long?>(null, 8, null, null), positions)
    }
}
