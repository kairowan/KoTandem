package io.kotandem.offline.cache

/**
 * Project Name: KoTandem
 * Class Name: OfflineCacheEntry
 * Description: 包含业务值、写入时间、数据版本和可选相对 TTL 的不可变缓存条目。
 *
 * [writtenAt] 使用仓库注入时钟的毫秒基准；[ttlMillis] 从写入时刻起计算，到期边界为
 * `writtenAt + ttlMillis`。版本只作为业务元数据保存和比较，仓库本身不根据它拒绝写入，
 * 版本去重由 `OfflineSync` 负责。
 */
data class OfflineCacheEntry<T>(
    val value: T,
    val writtenAt: Long,
    val version: Long = 0,
    val ttlMillis: Long? = null,
) {
    init {
        require(version >= 0) { "Invalid cache version" }
        require(ttlMillis == null || ttlMillis > 0) { "Invalid cache TTL" }
    }

    /** 返回在当前时钟毫秒值下是否已到期；没有 TTL 时永不到期。 */
    fun isExpired(nowMillis: Long): Boolean {
        val ttl = ttlMillis ?: return false
        if (writtenAt > Long.MAX_VALUE - ttl) return false
        return nowMillis >= writtenAt + ttl
    }
}
