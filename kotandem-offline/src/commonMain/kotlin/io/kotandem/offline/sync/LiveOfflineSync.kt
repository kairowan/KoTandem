package io.kotandem.offline.sync

import io.kotandem.contract.codec.responseJson
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineCacheMissException
import io.kotandem.offline.cache.OfflineCodec
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/** 基于显式 [KSerializer] 与共享 JSON 编解码器的 [OfflineCodec] 工厂，零反射。 */
fun <T> offlineJsonCodec(serializer: KSerializer<T>): OfflineCodec<T> = object : OfflineCodec<T> {
    override fun encode(value: T): String = responseJson.encodeToString(serializer, value)
    override fun decode(encoded: String): T = responseJson.decodeFromString(serializer, encoded)
}

/** 基于 KoTandem 共享 JSON 编解码器的一行无反射 [OfflineCodec] 工厂，省去手写编解码样板。 */
inline fun <reified T> offlineJsonCodec(): OfflineCodec<T> = offlineJsonCodec(serializer<T>())

/**
 * 持续消费服务端实时 [stream]，将每条 [Change] 经 [OfflineSync] 原子写入本地缓存并推进游标，
 * 仅在状态真正被应用（跳过过期/重复版本）时向下游发射最新业务值。
 */
fun <T> OfflineSync<T>.bindStream(
    account: String,
    key: String,
    subscription: String,
    stream: Flow<Change<T>>,
): Flow<T> = flow {
    var lastApplied = applyChanges(account, key, subscription, emptyList())
    stream.collect { change ->
        val before = lastApplied
        val after = applyChanges(account, key, subscription, listOf(change))
        if (after != null && (change.snapshot || before == null || after > before)) {
            lastApplied = after
            emit(change.value)
        }
    }
}

/**
 * KoTandem 全栈实时离线观察原语：
 * 1. 首先零延迟发射本地 [OfflineRepository] 中的有效缓存（离线也可瞬间首屏渲染）；
 * 2. 随即持续消费服务端实时 [stream]，通过 [OfflineSync] 原子更新缓存并持久化游标；
 * 3. 按值相等去重，直接向 Compose / SwiftUI / KMP ViewModel 发射最新一致状态。
 */
fun <T> OfflineRepository<T>.observeLive(
    account: String,
    key: String,
    subscription: String,
    cursors: OfflineCursorStore,
    stream: Flow<Change<T>>,
): Flow<T> = flow {
    var hasEmitted = false
    var lastValue: T? = null
    suspend fun emitDistinct(value: T) {
        if (!hasEmitted || lastValue != value) {
            emit(value)
            hasEmitted = true
            lastValue = value
        }
    }
    try {
        val cached = observe(account, key, FetchPolicy.CACHE_ONLY) { null }.firstOrNull()
        if (cached != null) emitDistinct(cached)
    } catch (_: OfflineCacheMissException) {
        // 无本地缓存时直接等待实时流的首条快照。
    }
    val sync = OfflineSync(this@observeLive, cursors)
    sync.bindStream(account, key, subscription, stream).collect { fresh ->
        emitDistinct(fresh)
    }
}
