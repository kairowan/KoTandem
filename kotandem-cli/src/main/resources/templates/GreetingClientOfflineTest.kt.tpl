package @pkg@.client.sdk

import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.store.InMemoryLocalStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: GreetingClientTest
 * Description: 验证 KMP 共享客户端与离线缓存仓库在公共测试源集中可独立运行。
 */
class GreetingClientTest {
    @Test
    fun readsCachedGreetingOffline() = runTest {
        val store = InMemoryLocalStore()
        val repository = OfflineRepository(store, StringOfflineCodec)
        repository.writeThrough("demo", "greeting:KoTandem", "Hello, KoTandem!", version = 1L)
        val client = GreetingClient("http://127.0.0.1:8080", tokenProvider = { null }, store = store)
        try {
            val result = client.cachedHello("demo", "KoTandem", FetchPolicy.CACHE_ONLY)
            assertEquals("Hello, KoTandem!", result)
        } finally {
            client.close()
        }
    }
}
