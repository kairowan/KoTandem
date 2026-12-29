package @pkg@.client.sdk

import @pkg@.contract.dto.@Name@Dto
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineCacheMissException
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: @Name@ClientTest
 * Description: 验证 @name@ 离线客户端的故障回退、实时同步和账户隔离。
 */
class @Name@ClientTest {
    private val item = @Name@Dto("item-1", "First")

    @Test
    fun onlyTransientFailuresAllowFallback() = runTest {
        var error = RpcError.UNAVAILABLE
        @Name@Client("http://127.0.0.1:1", { throw RpcFailure(error) }).use { client ->
            val snapshot = flowOf(Change(1L, item, snapshot = true))
            client.observeLive@Name@("demo", item.id, snapshot).toList()
            assertEquals(item, client.cached@Name@("demo", item.id))
            assertEquals(RpcError.UNAVAILABLE, assertFailsWith<RpcFailure> {
                client.cached@Name@("other", item.id)
            }.error)
            for (denied in listOf(RpcError.UNAUTHENTICATED, RpcError.FORBIDDEN, RpcError.NOT_FOUND)) {
                error = denied
                for (policy in listOf(FetchPolicy.NETWORK_FIRST, FetchPolicy.CACHE_AND_NETWORK)) {
                    val failure = assertFailsWith<RpcFailure> { client.cached@Name@("demo", item.id, policy) }
                    assertEquals(denied, failure.error)
                }
            }
        }
    }

    @Test
    fun rejectedChangesLeaveCacheAndCursorIntact() = runTest {
        @Name@Client("http://127.0.0.1:1", { error("Unexpected network access") }).use { client ->
            suspend fun sync(change: Change<@Name@Dto>) =
                client.observeLive@Name@("demo", item.id, flowOf(change)).toList()

            assertEquals(listOf(item), sync(Change(1L, item, snapshot = true)))
            for (invalid in listOf(item.copy(id = "other"), item.copy(name = " "))) {
                assertFailsWith<RpcFailure> { sync(Change(2L, invalid)) }
                assertEquals(item, client.cached@Name@("demo", item.id, FetchPolicy.CACHE_ONLY))
            }
            val updated = item.copy(name = "Updated")
            assertEquals(listOf(item, updated), sync(Change(2L, updated)))
            assertFailsWith<OfflineCacheMissException> {
                client.cached@Name@("other", item.id, FetchPolicy.CACHE_ONLY)
            }
        }
    }

    @Test
    fun queuedChangesAreIsolatedByAccount() = runTest {
        @Name@Client("http://127.0.0.1:1", { error("Unexpected network access") }).use { client ->
            val queued = client.enqueueChange("demo", "v1.@name@.update", item.id, "idem-1")
            assertEquals("idem-1", queued.idempotencyKey)
            assertEquals(listOf(queued), client.pendingChanges("demo"))
            assertTrue(client.pendingChanges("other").isEmpty())
        }
    }
}
