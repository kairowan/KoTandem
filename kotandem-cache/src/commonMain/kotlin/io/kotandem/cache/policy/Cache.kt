package io.kotandem.cache.policy

import io.kotandem.cache.codec.CacheCodec
import io.kotandem.cache.store.CacheStore
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.cache.store.CacheWrite
import io.kotandem.core.context.requestContextOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val CACHE_STRIPE_COUNT = 64
private const val CACHE_ENTRY_LEGACY_NULL = 0
private const val CACHE_ENTRY_LEGACY_VALUE = 1
private const val CACHE_ENTRY_VALUE = 2
private const val CACHE_ENTRY_NULL = 3
private const val CACHE_ENTRY_EXPIRY_BYTES = 8
private const val CACHE_ENTRY_HEADER_BYTES = 1 + CACHE_ENTRY_EXPIRY_BYTES

/** L1 条目保存值或空值标记以及单调时钟到期时间。 */
private class CacheLocalEntry<V>(val value: V?, val expiresAt: TimeMark)

/** 单次查找结果；present 为 true 时 value 可以为 null（空值缓存）。 */
private class CacheLookup<V>(val present: Boolean, val value: V?)

/** 解码后的 L2 条目；expiresAtMillis 为 null 表示旧格式未携带绝对到期时间。 */
private class CacheDecodedEntry<V>(val present: Boolean, val value: V?, val expiresAtMillis: Long?)

/** 每个键独立的失效版本与正在进行的加载；对象身份同时区分被清理后重建的键状态。 */
private class CacheKeyState<V> {
    var epoch = 0L
    var flight: CacheFlight<V>? = null
}

/** 同键正在进行的加载；失效时标记 invalidated 并移出键状态，拒绝失效前的回填与等待结果。 */
private class CacheFlight<V>(
    val state: CacheKeyState<V>,
    val epoch: Long,
    val result: CompletableDeferred<CacheOutcome<V>>,
) {
    var invalidated = false
}

/** 一次加载的完成结果；error 为 null 表示成功，retry 表示等待者应重新尝试加载。 */
private class CacheOutcome<V>(val value: V?, val error: Throwable?, val retry: Boolean = false)

/**
 * Project Name: KoTandem
 * Class Name: Cache
 * Description: 组合有界 L1、可选 L2、同键 SingleFlight、空值缓存与抖动 TTL 的两层缓存。
 *
 * 只缓存可公开、可重建的数据。认证、权限和会话撤销结果不得套用本策略，撤销必须直读权威源或显式同步失效。
 * 并发加载同一键时只执行一次加载器，其余调用等待结果；等待者取消只取消自己，加载者取消会让等待者重新检查缓存并重试。
 * 同一键的查找、回填、写入与失效在同一个条带锁内串行，不同键维护独立的失效版本；
 * 失效会让当时正在进行的同键加载不再回填，等待旧加载的调用者也会重新检查缓存而不返回失效前的结果。
 * 写入时 [CachePolicy.jitter] 只计算一次实际 TTL，编码条目携带同一时刻的绝对到期时间（可注入 [CacheWallClock]）；
 * 从 L2 回填 L1 时按剩余有效期设置 L1 TTL，不再应用抖动，已过期的条目按未命中处理并尝试清理 L2。
 * 可注入 [CacheInvalidationPublisher]，本地失效完成后广播键名；远端实例通过 [invalidateLocal] 只清理本地层。
 * L1 容量满时先回收过期项，再淘汰最久未使用的条目。
 * 加载器与同键等待受当前 RequestContext 的剩余期限约束；超时以超时取消传播，不写入缓存。
 */
class Cache<V : Any>(
    private val policy: CachePolicy,
    private val codec: CacheCodec<V>,
    private val store: CacheStore? = null,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val observer: CacheObserver = CacheObserver.None,
    private val wallClock: CacheWallClock = CacheWallClock.System,
    private val invalidation: CacheInvalidationPublisher? = null,
) : CacheInvalidator {
    private val state = Mutex()
    private val local = LinkedHashMap<String, CacheLocalEntry<V>>()
    private val keyStates = HashMap<String, CacheKeyState<V>>()
    private val stripes = Array(CACHE_STRIPE_COUNT) { Mutex() }

    /** 只读取缓存；未命中或缓存空值时返回 null。 */
    suspend fun get(key: String): V? {
        val lookup = stripes[stripeOf(key)].withLock { lookupLocked(key) }
        return if (lookup.present) lookup.value else null
    }

    /**
     * 批量读取缓存，未命中不出现在结果中，缓存的空值以 [Map.containsKey] 可区分。
     * L1 未命中的键只调用一次 [CacheStore.getAll]；适配器可把它合并为一次 L2 往返。
     * 读取与失效按涉及键的条带锁串行，回填使用每个键各自的失效版本。
     */
    suspend fun getAll(keys: Collection<String>): Map<String, V?> {
        if (keys.isEmpty()) return emptyMap()
        val wanted = keys.distinct()
        val values = LinkedHashMap<String, V?>()
        val missing = ArrayList<String>()
        val observedStates = HashMap<String, CacheKeyState<V>>()
        val epochs = HashMap<String, Long>()
        withStripes(wanted) {
            var l1Hits = 0
            state.withLock {
                for (key in wanted) {
                    val entry = local.remove(key)
                    if (entry != null && !entry.expiresAt.hasPassedNow()) {
                        local[key] = entry
                        values[key] = entry.value
                        l1Hits++
                    } else {
                        missing += key
                    }
                    val keyState = keyStates.getOrPut(key) { CacheKeyState() }
                    observedStates[key] = keyState
                    epochs[key] = keyState.epoch
                }
            }
            repeat(l1Hits) { hit(CacheHitSource.L1) }
            val target = store
            if (target != null && missing.isNotEmpty()) {
                val stored = try {
                    target.getAll(missing)
                } catch (_: CacheUnavailable) {
                    degrade()
                    null
                }
                if (stored != null) {
                    val expired = ArrayList<String>()
                    for (key in missing) {
                        val bytes = stored[key] ?: continue
                        val decoded = decodeEntry(bytes)
                        if (!decoded.present) {
                            degrade()
                            continue
                        }
                        val observedState = observedStates[key] ?: continue
                        val epoch = epochs[key] ?: continue
                        if (observedState.epoch != epoch) continue
                        val ttl: Duration
                        val expiry = decoded.expiresAtMillis
                        if (expiry == null) {
                            ttl = legacyTtlSeconds(decoded.value).seconds
                        } else {
                            val remaining = expiry - wallClock.nowMillis()
                            if (remaining <= 0) {
                                expired += key
                                continue
                            }
                            ttl = remaining.milliseconds
                        }
                        values[key] = decoded.value
                        hit(CacheHitSource.L2)
                        state.withLock {
                            val current = keyStates[key]
                            if (current === observedState && current.epoch == epoch) {
                                putLocalLocked(key, decoded.value, ttl)
                            }
                        }
                    }
                    if (expired.isNotEmpty()) {
                        try {
                            target.applyAll(expired.map { CacheWrite.Remove(it) })
                        } catch (_: CacheUnavailable) {
                            degrade()
                        }
                    }
                }
            }
            state.withLock {
                for (key in missing) {
                    val keyState = keyStates[key]
                    if (keyState != null) pruneStateLocked(key, keyState)
                }
            }
        }
        return values
    }

    /**
     * 读取缓存，未命中时执行 [loader] 并把结果同时写入两层缓存（null 进入空值缓存）。
     * 同键并发调用共享一次加载；加载失败向所有等待者传播，不缓存异常。
     * 加载器在条带锁外执行；加载期间发生同键失效时结果不回填，等待者重新检查缓存。
     */
    suspend fun getOrLoad(key: String, loader: suspend () -> V?): V? {
        while (true) {
            currentCoroutineContext().ensureActive()
            var leading = false
            var selected: CacheFlight<V>? = null
            var found: CacheLookup<V>? = null
            stripes[stripeOf(key)].withLock {
                val lookup = lookupLocked(key)
                if (lookup.present) {
                    found = lookup
                    return@withLock
                }
                leading = state.withLock {
                    val keyState = keyStates.getOrPut(key) { CacheKeyState() }
                    val existing = keyState.flight
                    if (existing != null) {
                        selected = existing
                        false
                    } else {
                        val created = CacheFlight(keyState, keyState.epoch, CompletableDeferred())
                        keyState.flight = created
                        selected = created
                        true
                    }
                }
            }
            found?.let { return it.value }
            val flight = selected ?: continue
            if (!leading) {
                observe { onMerged() }
                val outcome = withRequestDeadline { flight.result.await() }
                val status = state.withLock {
                    val current = keyStates[key]
                    flight.invalidated to (current === flight.state && current.epoch == flight.epoch)
                }
                if (status.first) continue
                val error = outcome.error
                if (error == null) {
                    if (!status.second) continue
                    return outcome.value
                }
                if (error is CancellationException && outcome.retry) continue
                throw error
            }

            var outcome = CacheOutcome<V>(null, CancellationException("Cache load cancelled"))
            try {
                val started = clock.markNow()
                val value: V? = try {
                    withRequestDeadline { loader() }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    observe { onLoad(started.elapsedNow()) }
                    throw error
                }
                observe { onLoad(started.elapsedNow()) }
                observe { onHit(CacheHitSource.LOADER) }
                val ttlSeconds = ttlSecondsFor(value)
                fill(
                    key,
                    flight,
                    value,
                    ttlSeconds,
                    wallClock.nowMillis() + ttlSeconds.toLong() * 1000L,
                )
                outcome = CacheOutcome(value, null)
                return value
            } catch (cancel: CancellationException) {
                outcome = CacheOutcome(null, cancel, retry = !currentCoroutineContext().isActive)
                throw cancel
            } catch (error: Throwable) {
                outcome = CacheOutcome(null, error)
                throw error
            } finally {
                withContext(NonCancellable) {
                    state.withLock {
                        if (flight.state.flight === flight) flight.state.flight = null
                        pruneStateLocked(key, flight.state)
                    }
                    flight.result.complete(outcome)
                }
            }
        }
    }

    /** 写入一个值；null 使用空值 TTL。L2 不可用时降级并保留 L1 写入，不向调用方抛错。 */
    suspend fun put(key: String, value: V?) {
        val ttlSeconds = ttlSecondsFor(value)
        val encoded = encodeEntry(value, wallClock.nowMillis() + ttlSeconds.toLong() * 1000L)
        var unavailable = false
        stripes[stripeOf(key)].withLock {
            state.withLock {
                val keyState = keyStateLocked(key)
                keyState.epoch++
                keyState.flight?.invalidated = true
                keyState.flight = null
                putLocalLocked(key, value, ttlSeconds.seconds)
            }
            val target = store
            if (target != null) {
                try {
                    target.put(key, encoded, ttlSeconds)
                } catch (_: CacheUnavailable) {
                    unavailable = true
                }
            }
        }
        if (unavailable) degrade()
    }

    /** 批量写入，空 map 不访问存储；L2 通过一次 [CacheStore.applyAll] 提交，失败前可能已部分生效。 */
    suspend fun putAll(values: Map<String, V?>) {
        if (values.isEmpty()) return
        val ttls = HashMap<String, Int>()
        val writes = ArrayList<CacheWrite>(values.size)
        val now = wallClock.nowMillis()
        for ((key, value) in values) {
            val ttlSeconds = ttlSecondsFor(value)
            ttls[key] = ttlSeconds
            writes += CacheWrite.Put(key, encodeEntry(value, now + ttlSeconds.toLong() * 1000L), ttlSeconds)
        }
        var unavailable = false
        withStripes(values.keys) {
            state.withLock {
                for ((key, value) in values) {
                    val keyState = keyStateLocked(key)
                    keyState.epoch++
                    keyState.flight?.invalidated = true
                    keyState.flight = null
                    putLocalLocked(key, value, ttls.getValue(key).seconds)
                }
            }
            val target = store
            if (target != null) {
                try {
                    target.applyAll(writes)
                } catch (_: CacheUnavailable) {
                    unavailable = true
                }
            }
        }
        if (unavailable) degrade()
    }

    /** 立即删除本地与 L2 中的指定键；L2 失败时抛出 [CacheUnavailable]，本地删除已生效。 */
    override suspend fun invalidate(key: String) {
        var unavailable: CacheUnavailable? = null
        stripes[stripeOf(key)].withLock {
            state.withLock { invalidateLocalKeyLocked(key) }
            val target = store
            if (target != null) {
                try {
                    target.remove(key)
                } catch (error: CacheUnavailable) {
                    unavailable = error
                }
            }
        }
        publishInvalidation(listOf(key))
        unavailable?.let {
            degrade()
            throw it
        }
    }

    /** 批量失效，先移除全部本地条目，再通过一次 [CacheStore.applyAll] 删除 L2；L2 失败时抛出 [CacheUnavailable]。 */
    suspend fun invalidateAll(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val unique = keys.distinct()
        var failure: CacheUnavailable? = null
        withStripes(unique) {
            state.withLock {
                for (key in unique) invalidateLocalKeyLocked(key)
            }
            val target = store
            if (target != null) {
                try {
                    target.applyAll(unique.map { CacheWrite.Remove(it) })
                } catch (unavailable: CacheUnavailable) {
                    failure = unavailable
                }
            }
        }
        publishInvalidation(unique)
        failure?.let {
            degrade()
            throw it
        }
    }

    /**
     * 只清理本地 L1、推进指定键的失效版本并让进行中的同键加载失效；不访问 L2，也不广播。
     * 供跨实例失效通知的订阅回调调用，普通失效请使用 [invalidate] 或 [invalidateAll]。
     */
    suspend fun invalidateLocal(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val unique = keys.distinct()
        withStripes(unique) {
            state.withLock {
                for (key in unique) invalidateLocalKeyLocked(key)
            }
        }
    }

    private suspend fun lookupLocked(key: String): CacheLookup<V> {
        var localHit: CacheLocalEntry<V>? = null
        var epoch = 0L
        val keyState = state.withLock {
            val entry = local.remove(key)
            if (entry != null && !entry.expiresAt.hasPassedNow()) {
                local[key] = entry
                localHit = entry
            }
            val current = keyStateLocked(key)
            epoch = current.epoch
            current
        }
        localHit?.let {
            hit(CacheHitSource.L1)
            return CacheLookup(true, it.value)
        }
        val target = store
        if (target == null) {
            state.withLock { pruneStateLocked(key, keyState) }
            return CacheLookup(false, null)
        }
        val bytes = try {
            target.get(key)
        } catch (_: CacheUnavailable) {
            degrade()
            state.withLock { pruneStateLocked(key, keyState) }
            return CacheLookup(false, null)
        }
        if (bytes == null) {
            state.withLock { pruneStateLocked(key, keyState) }
            return CacheLookup(false, null)
        }
        val decoded = decodeEntry(bytes)
        if (!decoded.present) {
            degrade()
            state.withLock { pruneStateLocked(key, keyState) }
            return CacheLookup(false, null)
        }
        val ttl: Duration
        val expiry = decoded.expiresAtMillis
        if (expiry == null) {
            ttl = legacyTtlSeconds(decoded.value).seconds
        } else {
            val remaining = expiry - wallClock.nowMillis()
            if (remaining <= 0) {
                try {
                    target.remove(key)
                } catch (_: CacheUnavailable) {
                    degrade()
                }
                state.withLock { pruneStateLocked(key, keyState) }
                return CacheLookup(false, null)
            }
            ttl = remaining.milliseconds
        }
        hit(CacheHitSource.L2)
        state.withLock {
            val current = keyStates[key]
            if (current === keyState && current.epoch == epoch) {
                putLocalLocked(key, decoded.value, ttl)
            }
        }
        return CacheLookup(true, decoded.value)
    }

    private suspend fun fill(
        key: String,
        flight: CacheFlight<V>,
        value: V?,
        ttlSeconds: Int,
        expiresAtMillis: Long,
    ) {
        val encoded = encodeEntry(value, expiresAtMillis)
        var unavailable = false
        stripes[stripeOf(key)].withLock {
            var accepted = false
            state.withLock {
                val current = keyStates[key]
                accepted = current === flight.state && current.epoch == flight.epoch &&
                    !flight.invalidated && current.flight === flight
                if (accepted) putLocalLocked(key, value, ttlSeconds.seconds)
            }
            if (!accepted) return@withLock
            val target = store
            if (target != null) {
                try {
                    target.put(key, encoded, ttlSeconds)
                } catch (_: CacheUnavailable) {
                    unavailable = true
                }
            }
        }
        if (unavailable) degrade()
    }

    private fun keyStateLocked(key: String): CacheKeyState<V> = keyStates.getOrPut(key) { CacheKeyState() }

    private fun invalidateLocalKeyLocked(key: String) {
        val keyState = keyStateLocked(key)
        keyState.epoch++
        keyState.flight?.invalidated = true
        keyState.flight = null
        local.remove(key)
        pruneStateLocked(key, keyState)
    }

    private fun pruneStateLocked(key: String, keyState: CacheKeyState<V>) {
        if (keyState.flight == null && !local.containsKey(key) && keyStates[key] === keyState) keyStates.remove(key)
    }

    private fun putLocalLocked(key: String, value: V?, ttl: Duration) {
        local.remove(key)
        local[key] = CacheLocalEntry(value, clock.markNow() + ttl)
        if (local.size > policy.localEntries) {
            val expired = local.filterValues { it.expiresAt.hasPassedNow() }.keys.toList()
            for (expiredKey in expired) removeLocalLocked(expiredKey)
            while (local.size > policy.localEntries) {
                removeLocalLocked(local.keys.first())
            }
        }
    }

    private fun removeLocalLocked(key: String) {
        local.remove(key)
        val keyState = keyStates[key] ?: return
        pruneStateLocked(key, keyState)
    }

    private fun ttlSecondsFor(value: V?): Int {
        val configured = if (value == null) policy.negativeTtlSeconds else policy.ttlSeconds
        val ttlSeconds = policy.jitter.apply(configured)
        require(ttlSeconds > 0) { "Cache TTL jitter must return a positive number of seconds" }
        return ttlSeconds
    }

    /** 旧格式条目没有绝对到期时间，回填 L1 时使用配置 TTL 而不再次应用抖动。 */
    private fun legacyTtlSeconds(value: V?): Int =
        if (value == null) policy.negativeTtlSeconds else policy.ttlSeconds

    private fun encodeEntry(value: V?, expiresAtMillis: Long): ByteArray {
        if (value == null) {
            val encoded = ByteArray(CACHE_ENTRY_HEADER_BYTES)
            encoded[0] = CACHE_ENTRY_NULL.toByte()
            writeLongBe(encoded, 1, expiresAtMillis)
            return encoded
        }
        val payload = codec.encode(value)
        val encoded = ByteArray(payload.size + CACHE_ENTRY_HEADER_BYTES)
        encoded[0] = CACHE_ENTRY_VALUE.toByte()
        writeLongBe(encoded, 1, expiresAtMillis)
        payload.copyInto(encoded, destinationOffset = CACHE_ENTRY_HEADER_BYTES)
        return encoded
    }

    private fun decodeEntry(bytes: ByteArray): CacheDecodedEntry<V> {
        if (bytes.isEmpty()) return CacheDecodedEntry(false, null, null)
        return when (bytes[0].toInt()) {
            CACHE_ENTRY_LEGACY_NULL ->
                if (bytes.size == 1) {
                    CacheDecodedEntry(true, null, null)
                } else {
                    CacheDecodedEntry(false, null, null)
                }
            CACHE_ENTRY_LEGACY_VALUE -> decodePayload(bytes, 1, null)
            CACHE_ENTRY_VALUE ->
                if (bytes.size >= CACHE_ENTRY_HEADER_BYTES) {
                    decodePayload(bytes, CACHE_ENTRY_HEADER_BYTES, readLongBe(bytes, 1))
                } else {
                    CacheDecodedEntry(false, null, null)
                }
            CACHE_ENTRY_NULL ->
                if (bytes.size == CACHE_ENTRY_HEADER_BYTES) {
                    CacheDecodedEntry(true, null, readLongBe(bytes, 1))
                } else {
                    CacheDecodedEntry(false, null, null)
                }
            else -> CacheDecodedEntry(false, null, null)
        }
    }

    private fun decodePayload(bytes: ByteArray, payloadOffset: Int, expiresAtMillis: Long?): CacheDecodedEntry<V> {
        return try {
            CacheDecodedEntry(true, codec.decode(bytes.copyOfRange(payloadOffset, bytes.size)), expiresAtMillis)
        } catch (_: Exception) {
            CacheDecodedEntry(false, null, null)
        }
    }

    private suspend fun publishInvalidation(keys: List<String>) {
        val publisher = invalidation ?: return
        try {
            publisher.publish(keys)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            degrade()
        }
    }

    private suspend fun <T> withStripes(keys: Collection<String>, block: suspend () -> T): T {
        val indexes = keys.map { stripeOf(it) }.distinct().sorted()
        suspend fun lockFrom(position: Int): T {
            if (position == indexes.size) return block()
            return stripes[indexes[position]].withLock { lockFrom(position + 1) }
        }
        return lockFrom(0)
    }

    private fun stripeOf(key: String): Int = (key.hashCode() and Int.MAX_VALUE) % CACHE_STRIPE_COUNT

    private suspend fun <T> withRequestDeadline(block: suspend () -> T): T {
        val deadline = requestContextOrNull()?.deadline ?: return block()
        if (deadline.expired) return withTimeout(0) { block() }
        return withTimeout(deadline.remaining.inWholeMilliseconds.coerceAtLeast(1)) { block() }
    }

    private fun observe(block: CacheObserver.() -> Unit) {
        try {
            observer.block()
        } catch (_: Exception) {
            // 指标出口失败不能改变缓存读写结果。
        }
    }

    private fun hit(source: CacheHitSource) = observe { onHit(source) }

    private fun degrade() = observe { onDegraded() }
}

private fun writeLongBe(target: ByteArray, offset: Int, value: Long) {
    for (index in 0 until CACHE_ENTRY_EXPIRY_BYTES) {
        target[offset + index] = (value ushr (56 - index * 8)).toByte()
    }
}

private fun readLongBe(source: ByteArray, offset: Int): Long {
    var value = 0L
    for (index in 0 until CACHE_ENTRY_EXPIRY_BYTES) {
        value = (value shl 8) or (source[offset + index].toLong() and 0xffL)
    }
    return value
}
