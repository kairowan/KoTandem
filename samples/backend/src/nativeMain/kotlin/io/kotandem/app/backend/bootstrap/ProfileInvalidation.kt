package io.kotandem.app.backend.bootstrap

import io.kotandem.cache.policy.Cache
import io.kotandem.cache.policy.CacheInvalidationChannel
import io.kotandem.cache.policy.bindRemoteInvalidations
import io.kotandem.cache.store.CacheStore
import io.kotandem.core.lifecycle.Resource
import io.kotandem.core.lifecycle.resource
import io.kotandem.core.logging.CacheEvent
import io.kotandem.core.logging.EventSink
import io.kotandem.data.outbox.OutboxRelay
import io.kotandem.data.postgres.outbox.PostgresInbox
import io.kotandem.data.postgres.outbox.PostgresOutboxStore
import io.kotandem.data.transaction.Database
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 所有实例共用同一 Redis 版本键。重复 DEL 安全，读取仍以已提交的数据库版本为准。 */
internal suspend fun profileInvalidation(
    scope: CoroutineScope,
    database: Database,
    cache: CacheStore,
    local: Cache<*>,
    channel: CacheInvalidationChannel,
    topic: String,
    events: EventSink,
): Resource {
    val key = Regex("profile:[^:]{1,64}:[0-9]+:[0-9]+")
    val relay = OutboxRelay(
        store = PostgresOutboxStore(database, topic),
        inbox = PostgresInbox(database, topic),
        dispatch = { message ->
            require(message.topic == topic && message.payload.matches(key))
            cache.remove(message.payload)
            // 直接发布以便通信失败时由中继重试。接收方只清理本地层，避免循环广播。
            channel.publish(listOf(message.payload))
        },
    )
    val subscription = channel.bindRemoteInvalidations(local)
    val job = scope.launch(Dispatchers.Default) {
        while (isActive) {
            try {
                val result = relay.dispatchOnce(limit = 1)
                if (result.failed > 0 || result.leaseLost > 0) events.record(CacheEvent.FAILURE)
                if (result.claimed == 0) delay(500)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                events.record(CacheEvent.FAILURE)
                delay(1_000)
            }
        }
    }
    return resource(close = {
        try {
            job.cancelAndJoin()
        } finally {
            subscription.close()
        }
    })
}
