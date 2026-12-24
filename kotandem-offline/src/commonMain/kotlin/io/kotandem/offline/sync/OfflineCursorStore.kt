package io.kotandem.offline.sync

import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.store.requireOfflineIdentifier

/**
 * Project Name: KoTandem
 * Class Name: OfflineCursorStore
 * Description: 以账户和订阅名称为隔离键持久化增量同步游标，供断线重连和进程重启后继续消费。
 *
 * 游标为非负 Long，按“账户命名空间 + subscription 键”保存到 LocalStore；不同账户或订阅互不可见。
 * save/load/clear 每次调用是存储层的原子读写，其他并发策略由调用方或 `OfflineSync` 的订阅锁保证。
 * 空账户或空订阅被拒绝；读取到无法解析或负数游标时抛出 IllegalStateException，不静默当作无游标。
 */
class OfflineCursorStore(internal val store: LocalStore) {
    /** 保存账户下某个订阅的最新游标，覆盖旧值；[cursor] 必须非负。 */
    suspend fun save(account: String, subscription: String, cursor: Long) {
        validate(account, subscription)
        require(cursor >= 0) { "Invalid cursor" }
        store.putString(namespace(account), subscription, cursor.toString())
    }

    /** 返回已保存游标；从未保存或已清除时返回 null，损坏值抛出 IllegalStateException。 */
    suspend fun load(account: String, subscription: String): Long? {
        validate(account, subscription)
        val raw = store.getString(namespace(account), subscription) ?: return null
        val cursor = raw.toLongOrNull()
        if (cursor == null || cursor < 0) throw IllegalStateException("Corrupt offline cursor")
        return cursor
    }

    /** 删除账户下某个订阅的游标，返回删除前是否存在。 */
    suspend fun clear(account: String, subscription: String): Boolean {
        validate(account, subscription)
        return store.delete(namespace(account), subscription)
    }

    /** 删除指定账户下的全部订阅游标，返回删除的键数量。 */
    suspend fun clearAll(account: String): Int {
        requireOfflineIdentifier(account, "account")
        return store.deleteNamespace(namespace(account))
    }

    private fun namespace(account: String): String = "offline.cursor:$account"

    private fun validate(account: String, subscription: String) {
        requireOfflineIdentifier(account, "account")
        requireOfflineIdentifier(subscription, "subscription")
    }
}
