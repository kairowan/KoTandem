package io.kotandem.offline.cache

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Project Name: KoTandem
 * Class Name: OptimisticHandle
 * Description: 持有一次乐观缓存写入的前值和预期记录，显式提交或在失败、冲突时回滚。
 *
 * 两个终态操作都是幂等的：[commit] 只保留当前乐观值并关闭回滚能力；[rollback] 只有缓存仍是本句柄写入的
 * 原始记录时才恢复前值（前值不存在则删除），若已被后续写入覆盖则返回 false 并保留较新值。所有结果由
 * 调用方决定，不会自动把冲突写回服务端。句柄方法自身互斥，不能并发提交与回滚。
 */
class OptimisticHandle<T> internal constructor(
    private val repository: OfflineRepository<T>,
    private val account: String,
    private val key: String,
    /** 乐观更新前的有效缓存条目；无前值或前值已过期时为 null。 */
    val previous: OfflineCacheEntry<T>?,
    /** 乐观更新写入的业务值；null 表示乐观删除。 */
    val value: T?,
    private val previousRaw: String?,
    private val expectedRaw: String?,
) {
    private val mutex = Mutex()
    private var resolved = false

    /**
     * 接受乐观值，不再允许回滚。仅第一次调用返回 true；已提交、已回滚或遇到更新的缓存写入后返回 false。
     * 本方法不访问网络，也不修改缓存内容。
     */
    suspend fun commit(): Boolean = mutex.withLock {
        if (resolved) return@withLock false
        resolved = true
        true
    }

    /**
     * 若缓存仍等于本次乐观写入，则恢复前值并返回 true；前值不存在时删除键。句柄已处理过或缓存已被
     * 其他写入覆盖时返回 false，且不修改当前缓存。存储异常向调用方传播并保留句柄以便重试。
     */
    suspend fun rollback(): Boolean = mutex.withLock {
        if (resolved) return@withLock false
        val restored = repository.restoreRaw(account, key, expectedRaw, previousRaw)
        resolved = true
        restored
    }
}
