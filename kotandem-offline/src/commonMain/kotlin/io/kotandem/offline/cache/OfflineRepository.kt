package io.kotandem.offline.cache

import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.store.TransactionalLocalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: OfflineRepository
 * Description: 为单一业务类型提供账户隔离的读写缓存、按策略回退网络和可回滚的乐观更新。
 *
 * 缓存按“账户命名空间 + 调用方键”存储，账户或键为空白时所有方法立即抛 [IllegalArgumentException]。
 * 策略不属于键的一部分；同一账户和键在不同策略之间共享缓存。自动网络写入使用版本 0、写入时仓库的
 * 默认 TTL；需要显式版本时使用 [writeThrough] 或 `OfflineSync`。本实例用互斥锁串行化缓存变更，
 * 但不会跨实例提供比较并交换语义，多个实例并发写同一键时按完成顺序后写覆盖先写。
 *
 * [observe] 是冷流，每次收集都会重新执行策略；取消会取消正在等待的网络调用并传播取消异常。流内按
 * 业务值相等去重，避免 CACHE_AND_NETWORK 在缓存与网络结果相同时重复发射。网络成功返回 null 表示资源
 * 已不存在：删除缓存、不发射 null。CACHE_ONLY 没有有效缓存时抛 [OfflineCacheMissException]；
 * 回退策略在没有有效缓存时传播原始网络异常；CACHE_AND_NETWORK 已发射缓存后遇到网络失败会正常结束。
 * 过期或无法解码的缓存视为未命中并在互斥锁内删除，然后按策略继续。
 */
class OfflineRepository<T>(
    private val store: LocalStore,
    private val codec: OfflineCodec<T>,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val defaultTtlMillis: Long? = null,
) {
    private val mutex = Mutex()

    init {
        require(defaultTtlMillis == null || defaultTtlMillis > 0) { "Invalid cache TTL" }
    }

    /**
     * 返回按 [policy] 读取的冷流。缓存或网络值只在值与上次发射不同（按 `equals`）时发射。
     *
     * `NETWORK_ONLY` 不读缓存，失败原样传播；`CACHE_ONLY` 只读有效缓存，未命中抛
     * [OfflineCacheMissException]；`CACHE_FIRST` 命中缓存时不调用网络；`NETWORK_FIRST` 网络失败时
     * 回退有效缓存；`CACHE_AND_NETWORK` 先发射缓存再尝试网络，有缓存时吞掉非取消网络失败并在
     * 缓存发射后结束。任何策略下网络成功都写穿，成功返回 null 则删除缓存。取消不会回退为缓存值。
     */
    fun observe(
        account: String,
        key: String,
        policy: FetchPolicy,
        fetch: suspend () -> T?,
    ): Flow<T> = flow {
        requireCacheIdentity(account, key)
        var hasEmitted = false
        var lastValue: T? = null
        suspend fun emitDistinct(value: T) {
            if (!hasEmitted || lastValue != value) {
                emit(value)
                hasEmitted = true
                lastValue = value
            }
        }

        when (policy) {
            FetchPolicy.CACHE_ONLY -> {
                val entry = readValid(account, key) ?: throw OfflineCacheMissException()
                emitDistinct(entry.value)
            }
            FetchPolicy.NETWORK_ONLY -> {
                val value = fetch()
                if (value == null) {
                    invalidate(account, key)
                } else {
                    writeThrough(account, key, value)
                    emitDistinct(value)
                }
            }
            FetchPolicy.CACHE_FIRST -> {
                val entry = readValid(account, key)
                if (entry != null) {
                    emitDistinct(entry.value)
                } else {
                    val value = fetch()
                    if (value == null) {
                        invalidate(account, key)
                    } else {
                        writeThrough(account, key, value)
                        emitDistinct(value)
                    }
                }
            }
            FetchPolicy.NETWORK_FIRST -> {
                val value = try {
                    fetch()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val fallback = readValid(account, key) ?: throw error
                    emitDistinct(fallback.value)
                    return@flow
                }
                if (value == null) {
                    invalidate(account, key)
                } else {
                    writeThrough(account, key, value)
                    emitDistinct(value)
                }
            }
            FetchPolicy.CACHE_AND_NETWORK -> {
                val cached = readValid(account, key)
                if (cached != null) emitDistinct(cached.value)
                val value = try {
                    fetch()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (cached == null) throw error
                    return@flow
                }
                if (value == null) {
                    invalidate(account, key)
                } else {
                    writeThrough(account, key, value)
                    emitDistinct(value)
                }
            }
        }
    }

    /**
     * 为只需最终值的调用方按 [policy] 读取一次，不发射中间缓存值。
     *
     * `CACHE_AND_NETWORK` 在此返回网络值（成功时），网络非取消失败时回到缓存；`CACHE_ONLY` 未命中抛
     * [OfflineCacheMissException]；其他策略在没有可用缓存时传播原始网络异常。网络成功返回 null 时删除
     * 缓存并返回 null。取消异常始终传播；网络失败的缓存回退与无缓存时传播原异常的规则与 [observe] 相同。
     */
    suspend fun read(account: String, key: String, policy: FetchPolicy, fetch: suspend () -> T?): T? {
        requireCacheIdentity(account, key)
        return when (policy) {
            FetchPolicy.NETWORK_ONLY -> fetchAndStore(account, key, fetch)
            FetchPolicy.CACHE_ONLY -> {
                val entry = readValid(account, key) ?: throw OfflineCacheMissException()
                entry.value
            }
            FetchPolicy.CACHE_FIRST -> readValid(account, key)?.value ?: fetchAndStore(account, key, fetch)
            FetchPolicy.NETWORK_FIRST, FetchPolicy.CACHE_AND_NETWORK ->
                readNetworkPreferred(account, key, fetch)
        }
    }

    /** 返回当前未过期的缓存条目；缺失、过期或损坏时返回 null，过期和损坏条目会被清理。 */
    suspend fun cached(account: String, key: String): OfflineCacheEntry<T>? {
        requireCacheIdentity(account, key)
        return readValid(account, key)
    }

    /**
     * 显式写穿一个带版本和可选相对 TTL 的缓存值，并返回写入的条目。
     *
     * [version] 必须非负；[ttlMillis] 省略时使用仓库默认 TTL，显式 null 表示不过期。编码失败不会写入
     * 部分记录。并发写同一账户和键时，最后获得仓库互斥锁的写入生效。
     */
    suspend fun writeThrough(
        account: String,
        key: String,
        value: T,
        version: Long = 0,
        ttlMillis: Long? = defaultTtlMillis,
    ): OfflineCacheEntry<T> {
        requireCacheIdentity(account, key)
        require(version >= 0) { "Invalid cache version" }
        require(ttlMillis == null || ttlMillis > 0) { "Invalid cache TTL" }
        val entry = OfflineCacheEntry(value, clock(), version, ttlMillis)
        val raw = encodeCacheEntry(entry, codec)
        mutex.withLock { store.putString(cacheNamespace(account), key, raw) }
        return entry
    }

    /** 删除一个缓存键，返回删除前是否存在；不会触发网络或其他键的修改。 */
    suspend fun invalidate(account: String, key: String): Boolean {
        requireCacheIdentity(account, key)
        return mutex.withLock { store.delete(cacheNamespace(account), key) }
    }

    /** 清除指定账户下的全部缓存条目，返回删除的键数量。 */
    suspend fun invalidateAll(account: String): Int {
        require(account.isNotBlank()) { "Missing account" }
        return mutex.withLock { store.deleteNamespace(cacheNamespace(account)) }
    }

    /**
     * 在当前有效缓存上应用 [transform] 并返回可回滚句柄，供调用方在提交成功时保留、失败时撤销。
     *
     * 变换在仓库互斥锁内执行且不可挂起，不能调用本仓库方法。`transform(null)` 用于无前值或前值已过期；
     * 返回 null 表示删除缓存。新条目沿用前值的版本和 TTL（保留显式“不过期”），无前值时使用版本 0
     * 与仓库默认 TTL。网络写入可能在本方法之后覆盖乐观值；[OptimisticHandle.rollback] 会检测这种变化
     * 并返回 false，不会覆盖较新的写入。失败回滚和冲突去留由调用方显式决定。
     */
    suspend fun optimisticUpdate(
        account: String,
        key: String,
        transform: (T?) -> T?,
    ): OptimisticHandle<T> {
        requireCacheIdentity(account, key)
        return mutex.withLock {
            val namespace = cacheNamespace(account)
            val raw = store.getString(namespace, key)
            val previous = raw?.let { decodeValidLocked(account, key, it) }
            val previousRaw = if (previous != null) raw else null
            val nextValue = transform(previous?.value)
            val entry: OfflineCacheEntry<T>? = if (nextValue == null) {
                null
            } else {
                OfflineCacheEntry(
                    value = nextValue,
                    writtenAt = clock(),
                    version = previous?.version ?: 0,
                    ttlMillis = if (previous != null) previous.ttlMillis else defaultTtlMillis,
                )
            }
            val expectedRaw = if (entry == null) null else encodeCacheEntry(entry, codec)
            if (expectedRaw == null) {
                store.delete(namespace, key)
            } else {
                store.putString(namespace, key, expectedRaw)
            }
            OptimisticHandle(
                repository = this,
                account = account,
                key = key,
                previous = previous,
                value = nextValue,
                previousRaw = previousRaw,
                expectedRaw = expectedRaw,
            )
        }
    }

    internal suspend fun restoreRaw(
        account: String,
        key: String,
        expectedRaw: String?,
        previousRaw: String?,
    ): Boolean = mutex.withLock {
        val namespace = cacheNamespace(account)
        if (store.getString(namespace, key) != expectedRaw) return@withLock false
        if (previousRaw == null) {
            store.delete(namespace, key)
        } else {
            store.putString(namespace, key, previousRaw)
        }
        true
    }

    /** 先获取仓储锁，再进入存储事务，与普通读写保持相同的锁顺序。 */
    internal suspend fun commitChange(
        account: String,
        key: String,
        value: T,
        version: Long,
        snapshot: Boolean,
        cursorStore: LocalStore,
        saveCursor: suspend () -> Unit,
    ) = mutex.withLock {
        suspend fun commit() {
            val namespace = cacheNamespace(account)
            val current = if (snapshot) null else store.getString(namespace, key)?.let { decodeValidLocked(account, key, it) }
            if (current == null || current.version < version) {
                val entry = OfflineCacheEntry(value, clock(), version, defaultTtlMillis)
                store.putString(namespace, key, encodeCacheEntry(entry, codec))
            }
            saveCursor()
        }
        if (store is TransactionalLocalStore && store === cursorStore) store.transaction { commit() }
        else commit()
    }

    private suspend fun fetchAndStore(account: String, key: String, fetch: suspend () -> T?): T? {
        val value = fetch()
        if (value == null) {
            invalidate(account, key)
        } else {
            writeThrough(account, key, value)
        }
        return value
    }

    private suspend fun readNetworkPreferred(account: String, key: String, fetch: suspend () -> T?): T? {
        val value = try {
            fetch()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return readValid(account, key)?.value ?: throw error
        }
        if (value == null) {
            invalidate(account, key)
        } else {
            writeThrough(account, key, value)
        }
        return value
    }

    private suspend fun readValid(account: String, key: String): OfflineCacheEntry<T>? {
        requireCacheIdentity(account, key)
        return mutex.withLock {
            val raw = store.getString(cacheNamespace(account), key) ?: return@withLock null
            decodeValidLocked(account, key, raw)
        }
    }

    private suspend fun decodeValidLocked(account: String, key: String, raw: String): OfflineCacheEntry<T>? {
        val entry = try {
            decodeCacheEntry(raw, codec)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            store.delete(cacheNamespace(account), key)
            return null
        }
        if (entry.isExpired(clock())) {
            store.delete(cacheNamespace(account), key)
            return null
        }
        return entry
    }
}
