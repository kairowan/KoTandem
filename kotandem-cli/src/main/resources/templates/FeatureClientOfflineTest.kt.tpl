package @pkg@.client.sdk

import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineCacheMissException
import io.kotandem.offline.store.InMemoryLocalStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: @Name@ClientTest
 * Description: 验证 @name@ 离线客户端的缓存未命中语义与离线写队列持久化。
 */
class @Name@ClientTest {
    @Test
    fun offlineCacheAndWriteQueueOperateWithoutNetwork() = runTest {
        val client = @Name@Client("http://127.0.0.1:1", { null }, InMemoryLocalStore())
        try {
            assertFailsWith<OfflineCacheMissException> {
                client.cached@Name@("demo", "item-1", FetchPolicy.CACHE_ONLY)
            }
            val queued = client.enqueueChange("demo", "v1.@name@.update", "item-1", "idem-1")
            assertEquals("idem-1", queued.idempotencyKey)
            assertEquals(1, client.pendingChanges("demo").size)
        } finally {
            client.close()
        }
    }
}
