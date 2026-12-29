package @pkg@.client.sdk

import @pkg@.client.proxy.Remote@Name@Api
import @pkg@.contract.dto.@Name@Dto
import io.kotandem.client.transport.ClientConfig
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.validate
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.OfflineMutation
import io.kotandem.offline.queue.OfflineWriteQueue
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.sync.OfflineCursorStore
import io.kotandem.offline.sync.observeLive
import io.kotandem.offline.sync.offlineJsonCodec
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

/**
 * Project Name: KoTandem
 * Class Name: @Name@Client
 * Description: 为 KMP 多端应用提供 @name@ 功能的网络调用、账户隔离离线缓存、实时游标同步与本地写队列门面。
 */
class @Name@Client(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
    store: LocalStore = InMemoryLocalStore(),
    defaultTtlMillis: Long? = 300_000L,
    configureClient: ClientConfig.() -> Unit = {},
) : AutoCloseable {
    private val cache = OfflineRepository(
        store,
        offlineJsonCodec(@Name@Dto.serializer()),
        defaultTtlMillis = defaultTtlMillis,
    )
    private val transport = KoTandemClient.create(baseUrl) {
        token { tokenProvider() }
        configureClient()
    }
    private val api = Remote@Name@Api(transport)
    private val cursors = OfflineCursorStore(store)
    private val queue = OfflineWriteQueue(store)

    /** 发起一次网络请求读取 @name@ 资料（客户端自动在发网前运行同构契约预检）。 */
    suspend fun get@Name@(id: String): @Name@Dto = api.get@Name@(id).also { validateResponse(id, it) }

    private fun validateResponse(id: String, value: @Name@Dto) {
        if (value.id != id || value.validate().isNotEmpty()) throw RpcFailure(RpcError.UNKNOWN)
    }

    /** 按离线策略读取 @name@ 资料，默认网络优先并在暂时性故障时回退账户隔离的本地缓存。 */
    suspend fun cached@Name@(
        account: String,
        id: String,
        policy: FetchPolicy = FetchPolicy.NETWORK_FIRST,
    ): @Name@Dto? = cache.readWithTransientFallback(account, "@name@:$id", policy) { get@Name@(id) }

    /** 先零延迟发射本地缓存，再持续应用服务端实时增量流并持久化游标，供移动端 UI 直接收集。 */
    fun observeLive@Name@(
        account: String,
        id: String,
        stream: Flow<Change<@Name@Dto>>,
    ): Flow<@Name@Dto> = cache.observeLive(
        account = account,
        key = "@name@:$id",
        subscription = "@name@.$id",
        cursors = cursors,
        stream = stream.onEach { validateResponse(id, it.value) },
    )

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
    override fun close() {
        transport.close()
    }
}
