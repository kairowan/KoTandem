package io.kotandem.cache.policy

/** 跨实例缓存失效通知的发布端口；只广播键名，不包含缓存值、加载结果或异常。 */
fun interface CacheInvalidationPublisher {
    /** 广播指定键已失效；实现失败时抛出 [io.kotandem.cache.store.CacheUnavailable]。 */
    suspend fun publish(keys: List<String>)
}

/** 缓存失效订阅句柄；关闭后停止接收后续通知，并由实现释放其持有的资源。 */
fun interface CacheInvalidationSubscription : AutoCloseable {
    /** 幂等关闭；重复关闭不产生额外效果。 */
    override fun close()
}

/**
 * 可注入的跨实例缓存失效通道：发布本实例的失效并订阅其他实例广播的失效键。
 * 订阅回调应由调用方应用到 [Cache.invalidateLocal]，避免再次广播。
 */
interface CacheInvalidationChannel : CacheInvalidationPublisher {
    /**
     * 开始订阅远端失效键批次。回调按接收顺序串行调用，实现可在后台独立连接上重连。
     * 返回的句柄关闭后停止接收并释放该订阅持有的连接。
     */
    suspend fun subscribe(onInvalidated: suspend (List<String>) -> Unit): CacheInvalidationSubscription
}

/** 订阅 [channel] 的远端失效并应用到 [cache] 的本地层；调用方负责在生命周期结束时关闭返回的句柄。 */
suspend fun CacheInvalidationChannel.bindRemoteInvalidations(cache: Cache<*>): CacheInvalidationSubscription =
    subscribe { keys -> cache.invalidateLocal(keys) }
