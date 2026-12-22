package io.kotandem.offline.sync

import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.requireCacheIdentity
import io.kotandem.offline.store.requireOfflineIdentifier
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Project Name: KoTandem
 * Class Name: OfflineSync
 * Description: 将带版本和快照标记的增量序列应用到缓存并持久化游标，拒绝重复、过期及跨越缺口的更新。
 *
 * 一个实例把某个账户和订阅的游标映射到调用方给出的缓存键。非快照增量必须紧接当前游标（`cursor + 1`）：
 * 版本小于等于游标的重复/过期更新被忽略；没有游标或出现缺口时抛出 [OfflineSyncException] /
 * [OfflineSyncGapException]，不推进游标。快照是服务端授权的重置：无论当前游标为何都写穿缓存并重置游标。
 * 应用更新时在仓库互斥锁内原子比较缓存条目的版本，缓存版本不低于该增量时保留较新缓存值，只推进游标。
 *
 * 每条变更按“写缓存、保存游标”顺序持久化，保存游标失败时留待下一次幂等重放；整批变更不是事务，后续
 * 变更失败时先前已经应用和持久化的进度保留。同一实例内按账户与订阅串行，跨实例同时消费同一订阅需上层
 * 分区或额外租约；缓存与游标使用同一 LocalStore 时由该存储提供实例内序列化。
 */
class OfflineSync<T>(
    private val repository: OfflineRepository<T>,
    private val cursors: OfflineCursorStore,
) {
    private val lockGuard = Mutex()
    private val locks = mutableMapOf<Pair<String, String>, Mutex>()

    /**
     * 按顺序应用 [changes] 并返回最终的已保存游标；空序列只读取并返回当前游标。
     *
     * [changes] 可来自 `kotandem-sync` 的订阅 Change 流，但调用方必须先收集到序列中；每个元素都已应用
     * 或显式忽略时才会处理下一个。负版本抛 [IllegalArgumentException]。发生校验或存储异常时异常传播，
     * 此前的变更和游标不回滚。缓存自动写入使用该仓库的默认 TTL 和显式传入的版本。
     */
    suspend fun applyChanges(
        account: String,
        key: String,
        subscription: String,
        changes: Iterable<Change<T>>,
    ): Long? {
        requireCacheIdentity(account, key)
        requireOfflineIdentifier(subscription, "subscription")
        val lock = lockGuard.withLock { locks.getOrPut(account to subscription) { Mutex() } }
        return lock.withLock {
            var cursor = cursors.load(account, subscription)
            for (change in changes) {
                val revision = change.revision
                require(revision >= 0) { "Invalid revision" }
                if (change.snapshot) {
                    repository.writeThrough(account, key, change.value, version = revision)
                    cursor = revision
                    cursors.save(account, subscription, revision)
                    continue
                }
                val current = cursor ?: throw OfflineSyncException("Snapshot required")
                if (revision <= current) continue
                if (revision - current != 1L) throw OfflineSyncGapException(current, revision)
                repository.writeIfVersionOlder(account, key, change.value, revision)
                cursor = revision
                cursors.save(account, subscription, revision)
            }
            cursor
        }
    }
}
