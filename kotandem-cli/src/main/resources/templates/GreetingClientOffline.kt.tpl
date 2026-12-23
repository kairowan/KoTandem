package @pkg@.client.sdk

import @pkg@.client.proxy.RemoteGreetingApi
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore

/**
 * Project Name: KoTandem
 * Class Name: GreetingClient
 * Description: 为 KMP 多端应用提供共享问候调用与离线缓存门面；默认内存存储仅用于开发与测试。
 */
class GreetingClient(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
    store: LocalStore = InMemoryLocalStore(),
    defaultTtlMillis: Long? = 300_000L,
) {
    private val transport = KoTandemClient(baseUrl) { tokenProvider() }
    private val greetings = RemoteGreetingApi(transport)
    private val cache = OfflineRepository(store, StringOfflineCodec, defaultTtlMillis = defaultTtlMillis)

    /** 使用共享契约发起一次网络问候调用。 */
    suspend fun hello(name: String): String = greetings.hello(name)

    /** 按离线策略读取问候语，默认网络优先并在非取消网络失败时回退账户隔离的本地缓存。 */
    suspend fun cachedHello(
        account: String,
        name: String,
        policy: FetchPolicy = FetchPolicy.NETWORK_FIRST,
    ): String? = cache.read(account, "greeting:$name", policy) { greetings.hello(name) }

    /** 释放底层 HTTP 客户端资源。 */
    fun close() {
        transport.close()
    }
}
