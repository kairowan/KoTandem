package @pkg@.client.sdk

import @pkg@.contract.dto.@Name@Dto
import io.kotandem.contract.validation.validate
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineCacheMissException
import io.kotandem.offline.store.InMemoryLocalStore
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
 * Description: 验证 @name@ 离线客户端的缓存语义、实时增量同步、同构校验与写队列持久化。
 */
class @Name@ClientTest {
    @Test
    fun offlineCacheLiveSyncValidationAndWriteQueueOperateWithoutNetwork() = runTest {
        assertTrue(@Name@Dto("item-1", "First").validate().isEmpty())
        assertEquals(listOf("id", "name"), @Name@Dto(" ", "").validate().map { it.field })

        val client = @Name@Client("http://127.0.0.1:1", { null }, InMemoryLocalStore())
        try {
            assertFailsWith<OfflineCacheMissException> {
                client.cached@Name@("demo", "item-1", FetchPolicy.CACHE_ONLY)
            }
            val synced = client.observeLive@Name@(
                account = "demo",
                id = "item-1",
                stream = flowOf(
                    Change(1L, @Name@Dto("item-1", "First"), snapshot = true),
                    Change(2L, @Name@Dto("item-1", "Updated"), snapshot = false),
                ),
            ).toList()
            assertEquals(listOf("First", "Updated"), synced.map { it.name })
            assertEquals("Updated", client.cached@Name@("demo", "item-1", FetchPolicy.CACHE_ONLY)?.name)

            val queued = client.enqueueChange("demo", "v1.@name@.update", "item-1", "idem-1")
            assertEquals("idem-1", queued.idempotencyKey)
            assertEquals(1, client.pendingChanges("demo").size)
        } finally {
            client.close()
        }
    }
}
