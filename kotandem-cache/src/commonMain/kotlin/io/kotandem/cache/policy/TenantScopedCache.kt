package io.kotandem.cache.policy

import io.kotandem.core.context.TenantId

/**
 * Project Name: KoTandem
 * Class Name: TenantScopedCache
 * Description: 把逻辑键限定到单个租户的命名空间，避免不同租户共享缓存条目、单飞加载或失效操作。
 *
 * 仅包装可公开、可重建的数据；认证、权限和会话撤销结果仍不得套用缓存。
 * 所有逻辑键都经 [tenantKey] 加前缀后交给底层 [Cache]，因此 L1、L2、SingleFlight 与失效只影响本租户。
 * 这里不验证调用者是否有权访问 tenantId；调用方必须从已认证请求解析并授权租户（通常先经 currentTenant）。
 * 该 helper 不记录键或值；调用方不得把完整键写入日志，也不能用它替代数据层 SQL 的租户过滤。
 */
class TenantScopedCache<V : Any>(
    val tenantId: TenantId,
    private val cache: Cache<V>,
) : CacheInvalidator {
    /** 读取本租户的缓存；未命中或缓存空值时返回 null。 */
    suspend fun get(key: String): V? = cache.get(tenantKey(tenantId, key))

    /** 批量读取本租户的缓存，未命中键不出现在结果中，缓存的空值以 [Map.containsKey] 区分。 */
    suspend fun getAll(keys: Collection<String>): Map<String, V?> {
        val scoped = LinkedHashMap<String, String>()
        for (key in keys) scoped[tenantKey(tenantId, key)] = key
        val values = cache.getAll(scoped.keys)
        val result = LinkedHashMap<String, V?>()
        for ((scopedKey, key) in scoped) {
            if (values.containsKey(scopedKey)) result[key] = values[scopedKey]
        }
        return result
    }

    /** 未命中时按本租户键加载并回填，同键并发加载只在同一租户内合并。 */
    suspend fun getOrLoad(key: String, loader: suspend () -> V?): V? = cache.getOrLoad(tenantKey(tenantId, key), loader)

    /** 写入本租户的一个值；null 使用空值 TTL。 */
    suspend fun put(key: String, value: V?) {
        cache.put(tenantKey(tenantId, key), value)
    }

    /** 批量写入本租户的值，仍由底层一次 [io.kotandem.cache.store.CacheStore.applyAll] 提交。 */
    suspend fun putAll(values: Map<String, V?>) {
        if (values.isEmpty()) return
        val scoped = LinkedHashMap<String, V?>(values.size)
        for ((key, value) in values) scoped[tenantKey(tenantId, key)] = value
        cache.putAll(scoped)
    }

    /** 仅删除本租户的指定键；L2 失败时抛出 [io.kotandem.cache.store.CacheUnavailable]，本地删除已生效。 */
    override suspend fun invalidate(key: String) {
        cache.invalidate(tenantKey(tenantId, key))
    }

    /** 仅删除本租户的指定键集合，本地层先全部失效，再通过底层批量入口删除 L2。 */
    suspend fun invalidateAll(keys: Collection<String>) {
        if (keys.isEmpty()) return
        cache.invalidateAll(keys.map { tenantKey(tenantId, it) }.distinct())
    }

    /** 只清理本租户的本地 L1，不访问 L2 也不广播；供远端失效通知回调使用。 */
    suspend fun invalidateLocal(keys: Collection<String>) {
        if (keys.isEmpty()) return
        cache.invalidateLocal(keys.map { tenantKey(tenantId, it) }.distinct())
    }
}

/**
 * 生成以租户 ID 长度定界的缓存键；租户 ID 与逻辑键的分隔符不会产生歧义。
 * 键中包含租户 ID 和原始逻辑键，只交给缓存层使用，禁止写入日志或错误消息。
 */
fun tenantKey(tenantId: TenantId, key: String): String =
    "tenant:${tenantId.value.length}:${tenantId.value}:$key"

/** 为新 [Cache] 创建只访问指定租户命名空间的包装。 */
fun <V : Any> Cache<V>.tenantScoped(tenantId: TenantId): TenantScopedCache<V> =
    TenantScopedCache(tenantId, this)
