package io.kotandem.cache.policy

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 内存总线中的订阅项，保存回调与关闭标记。 */
private class CacheInvalidationSubscriber(val onInvalidated: suspend (List<String>) -> Unit) {
    var active = true
}

/**
 * Project Name: KoTandem
 * Class Name: InMemoryCacheInvalidationBus
 * Description: 在同一进程内按订阅顺序广播键批次失效通知的可注入内存总线。
 *
 * 用于单进程多缓存实例与测试；不保存、记录或传递缓存值。
 * 订阅句柄关闭后不再收到后续通知，总线不持有后台资源。
 */
class InMemoryCacheInvalidationBus : CacheInvalidationChannel {
    private val mutex = Mutex()
    private val subscribers = mutableListOf<CacheInvalidationSubscriber>()

    override suspend fun publish(keys: List<String>) {
        if (keys.isEmpty()) return
        val targets = mutex.withLock {
            subscribers.removeAll { !it.active }
            subscribers.map { it.onInvalidated }
        }
        for (target in targets) target(keys)
    }

    override suspend fun subscribe(onInvalidated: suspend (List<String>) -> Unit): CacheInvalidationSubscription {
        val subscriber = CacheInvalidationSubscriber(onInvalidated)
        mutex.withLock { subscribers += subscriber }
        return CacheInvalidationSubscription { subscriber.active = false }
    }
}
