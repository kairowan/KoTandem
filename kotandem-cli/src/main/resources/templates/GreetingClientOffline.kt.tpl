package @pkg@.client.sdk

import @pkg@.client.proxy.RemoteGreetingApi
import io.kotandem.client.transport.ClientConfig
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.sync.OfflineCursorStore
import io.kotandem.offline.sync.observeLive
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.Flow

/**
 * Project Name: KoTandem
 * Class Name: GreetingClient
 * Description: 为 KMP 多端应用提供共享问候调用、客户端插件扩展、离线缓存与实时游标同步门面；默认内存存储仅用于开发与测试。
 */
class GreetingClient(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
    store: LocalStore = InMemoryLocalStore(),
    defaultTtlMillis: Long? = 300_000L,
    configureClient: ClientConfig.() -> Unit = {},
) : AutoCloseable {
    private val cache = OfflineRepository(store, StringOfflineCodec, defaultTtlMillis = defaultTtlMillis)
    private val transport = KoTandemClient.create(baseUrl) {
        token { tokenProvider() }
        configureClient()
    }
    private val greetings = RemoteGreetingApi(transport)
    private val cursors = OfflineCursorStore(store)

    /** 使用共享契约发起一次网络问候调用（发网前自动执行客户端同构预检）。 */
    suspend fun hello(name: String): String = greetings.hello(name)

    private fun greetingKey(name: String): String = "greeting:$name"

    /** 仅读取当前账户的有效缓存，未命中时返回 null，存储故障继续向上抛出。 */
    suspend fun lastGreeting(account: String, name: String): String? =
        cache.cached(account, greetingKey(name))?.value

    /** 按离线策略读取问候语，默认网络优先并在暂时性故障时回退账户隔离的本地缓存。 */
    suspend fun cachedHello(
        account: String,
        name: String,
        policy: FetchPolicy = FetchPolicy.NETWORK_FIRST,
    ): String? = cache.readWithTransientFallback(account, greetingKey(name), policy) { hello(name) }

    /** 先零延迟发射本地缓存，再持续消费服务端实时变更流并持久化游标。 */
    fun observeLiveHello(
        account: String,
        name: String,
        stream: Flow<Change<String>>,
    ): Flow<String> = cache.observeLive(
        account = account,
        key = greetingKey(name),
        subscription = "greeting.$name",
        cursors = cursors,
        stream = stream,
    )

    /** 释放底层 HTTP 客户端资源。 */
    override fun close() {
        transport.close()
    }
}
