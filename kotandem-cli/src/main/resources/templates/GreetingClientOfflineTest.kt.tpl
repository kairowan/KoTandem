package @pkg@.client.sdk

import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.store.InMemoryLocalStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
        GreetingClient(
            baseUrl = "http://127.0.0.1:@port@",
            tokenProvider = { error("Unexpected network access") },
            store = store,
        ).use { client ->
            assertNull(client.lastGreeting("other", "KoTandem"))
            assertNull(client.lastGreeting("demo", "missing"))
            assertEquals("Hello, KoTandem!", client.lastGreeting("demo", "KoTandem"))
            assertEquals("Hello, KoTandem!", client.cachedHello("demo", "KoTandem", FetchPolicy.CACHE_ONLY))
        }
    }
}
