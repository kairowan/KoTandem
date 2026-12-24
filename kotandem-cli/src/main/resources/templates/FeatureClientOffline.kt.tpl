package @pkg@.client.sdk

import @pkg@.client.proxy.Remote@Name@Api
import @pkg@.contract.dto.@Name@Dto
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.codec.responseJson
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineCodec
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.OfflineMutation
import io.kotandem.offline.queue.OfflineWriteQueue
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore

/**
 * Project Name: KoTandem
 * Class Name: @Name@Client
 * Description: 为 KMP 多端应用提供 @name@ 功能的网络调用、账户隔离离线缓存与本地写队列门面。
 */
class @Name@Client(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
    store: LocalStore = InMemoryLocalStore(),
    defaultTtlMillis: Long? = 300_000L,
) {
    private val transport = KoTandemClient(baseUrl) { tokenProvider() }
    private val api = Remote@Name@Api(transport)
    private val codec = object : OfflineCodec<@Name@Dto> {
        override fun encode(value: @Name@Dto): String = responseJson.encodeToString(@Name@Dto.serializer(), value)
        override fun decode(encoded: String): @Name@Dto = responseJson.decodeFromString(@Name@Dto.serializer(), encoded)
    }
    private val cache = OfflineRepository(store, codec, defaultTtlMillis = defaultTtlMillis)
    private val queue = OfflineWriteQueue(store)

    /** 发起一次网络请求读取 @name@ 资料。 */
    suspend fun get@Name@(id: String): @Name@Dto = api.get@Name@(id)

    /** 按离线策略读取 @name@ 资料，默认网络优先并在非取消网络故障时回退账户隔离的本地缓存。 */
    suspend fun cached@Name@(
        account: String,
        id: String,
        policy: FetchPolicy = FetchPolicy.NETWORK_FIRST,
    ): @Name@Dto? = cache.read(account, "@name@:$id", policy) { api.get@Name@(id) }

    /** 将离线写意图按幂等键入队持久化，待联网后由业务同步流程提交。 */
    suspend fun enqueueChange(
        account: String,
        operation: String,
        payload: String,
        idempotencyKey: String,
    ): OfflineMutation = queue.enqueue(account, operation, payload, idempotencyKey)

    /** 返回当前账户尚未提交完成的离线写入记录。 */
    suspend fun pendingChanges(account: String): List<OfflineMutation> = queue.all(account)

    /** 释放底层 HTTP 客户端资源。 */
    fun close() {
        transport.close()
    }
}
