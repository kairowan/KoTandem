package io.kotandem.declarative.runtime

import io.kotandem.cache.codec.CacheCodec
import io.kotandem.cache.policy.Cache
import io.kotandem.cache.policy.CacheInvalidationPublisher
import io.kotandem.cache.policy.CacheObserver
import io.kotandem.cache.policy.CachePolicy
import io.kotandem.cache.policy.CacheWallClock
import io.kotandem.cache.policy.TtlJitter
import io.kotandem.cache.store.CacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

/** 写入缓存层的无反射负载：结果类型标签与已编码值，bytes 为 null 表示已缓存的空结果。 */
internal class CachedPayload(val type: String, val bytes: ByteArray?)

/** 仅负责声明式缓存负载的二进制框架，区分空结果并保存结果类型标签便于发现误用。 */
internal object CachedPayloadCodec : CacheCodec<CachedPayload> {
    override fun encode(value: CachedPayload): ByteArray {
        val type = value.type.encodeToByteArray()
        val payload = value.bytes
        val encoded = ByteArray(5 + type.size + (payload?.size ?: 0))
        encoded[0] = if (payload == null) 0 else 1
        writeInt(encoded, 1, type.size)
        type.copyInto(encoded, 5)
        payload?.copyInto(encoded, 5 + type.size)
        return encoded
    }

    override fun decode(bytes: ByteArray): CachedPayload {
        require(bytes.size >= 5) { "Invalid declarative cache payload" }
        val kind = bytes[0].toInt()
        require(kind == 0 || kind == 1) { "Invalid declarative cache payload" }
        val length = readInt(bytes, 1)
        require(length >= 0 && 5 + length <= bytes.size) { "Invalid declarative cache payload" }
        val type = bytes.decodeToString(5, 5 + length)
        val payload = if (kind == 0) {
            require(bytes.size == 5 + length) { "Invalid declarative cache payload" }
            null
        } else {
            bytes.copyOfRange(5 + length, bytes.size)
        }
        return CachedPayload(type, payload)
    }
}

/**
 * Project Name: KoTandem
 * Class Name: DeclarativeCache
 * Description: 按方法注解的 TTL 复用 cache 模块的两层缓存、SingleFlight 与失效广播。
 *
 * 每种 TTL 各自持有一个 Cache 实例，共享存储与负载编解码；失效遍历已创建的全部实例。
 * 空结果同样进入缓存并占用 TTL，值编解码由生成包装类注入的 CacheCodec 完成，全程无反射。
 */
class DeclarativeCache(
    private val store: CacheStore? = null,
    private val localEntries: Int = 256,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val observer: CacheObserver = CacheObserver.None,
    private val wallClock: CacheWallClock = CacheWallClock.System,
    private val invalidation: CacheInvalidationPublisher? = null,
    private val jitter: TtlJitter = TtlJitter.none,
) {
    private val lock = Mutex()
    private val caches = mutableMapOf<Int, Cache<CachedPayload>>()

    init {
        require(localEntries > 0) { "Declarative cache local entries must be positive" }
    }

    private suspend fun cacheFor(ttlSeconds: Int): Cache<CachedPayload> {
        require(ttlSeconds > 0) { "Declarative cache TTL must be positive" }
        return lock.withLock {
            caches.getOrPut(ttlSeconds) {
                Cache(
                    CachePolicy(
                        ttlSeconds = ttlSeconds,
                        negativeTtlSeconds = ttlSeconds,
                        localEntries = localEntries,
                        jitter = jitter,
                    ),
                    CachedPayloadCodec,
                    store,
                    clock,
                    observer,
                    wallClock,
                    invalidation,
                )
            }
        }
    }

    internal suspend fun <T : Any> load(
        key: String,
        type: String,
        ttlSeconds: Int,
        codec: CacheCodec<T>,
        loader: suspend () -> T?,
    ): T? {
        val cache = cacheFor(ttlSeconds)
        val payload = cache.getOrLoad(key) {
            val value = loader()
            if (value == null) CachedPayload(type, null) else CachedPayload(type, codec.encode(value))
        } ?: error("Declarative cache returned no payload")
        require(payload.type == type) { "Declarative cache type mismatch for key" }
        val bytes = payload.bytes ?: return null
        return codec.decode(bytes)
    }

    internal suspend fun invalidate(key: String) {
        val active = lock.withLock { caches.values.toList() }
        var failure: Throwable? = null
        for (cache in active) {
            try {
                cache.invalidate(key)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                if (failure == null) failure = error
            }
        }
        if (active.isEmpty()) {
            // 尚未在本地创建任何 TTL 缓存时，仍需清理共享 L2 并向其它实例广播该键。
            val target = store
            if (target != null) {
                try {
                    target.remove(key)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    if (failure == null) failure = error
                }
            }
            val publisher = invalidation
            if (publisher != null) {
                try {
                    publisher.publish(listOf(key))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // 与 Cache 的广播失败策略一致：失效广播降级不能改变本地已成功的删除结果。
                }
            }
        }
        failure?.let { throw it }
    }

    /** 应用其它实例广播的失效键：只清理本地各 TTL 缓存，不访问 L2，也不再次广播。 */
    suspend fun invalidateLocal(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val unique = keys.distinct()
        val active = lock.withLock { caches.values.toList() }
        for (cache in active) cache.invalidateLocal(unique)
    }
}

private fun writeInt(target: ByteArray, offset: Int, value: Int) {
    target[offset] = (value ushr 24).toByte()
    target[offset + 1] = (value ushr 16).toByte()
    target[offset + 2] = (value ushr 8).toByte()
    target[offset + 3] = value.toByte()
}

private fun readInt(source: ByteArray, offset: Int): Int =
    (source[offset].toInt() shl 24) or
        ((source[offset + 1].toInt() and 0xff) shl 16) or
        ((source[offset + 2].toInt() and 0xff) shl 8) or
        (source[offset + 3].toInt() and 0xff)
