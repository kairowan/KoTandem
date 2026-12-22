package io.kotandem.offline.cache

import io.kotandem.offline.store.optionalLong
import io.kotandem.offline.store.requireLong
import io.kotandem.offline.store.requireOfflineIdentifier
import io.kotandem.offline.store.requireString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 生成账户专属的缓存命名空间，不解析账户字符串，因此任意非空账户都互不碰撞。 */
internal fun cacheNamespace(account: String): String = "offline.cache:$account"

/** 校验缓存账户和业务键，二者均为空白时在访问存储或网络前直接拒绝。 */
internal fun requireCacheIdentity(account: String, key: String) {
    requireOfflineIdentifier(account, "account")
    requireOfflineIdentifier(key, "cache key")
}

/** 将业务值经 codec 编码后连同版本、写入时间和可选 TTL 包装为单个 JSON 文本记录。 */
internal fun <T> encodeCacheEntry(entry: OfflineCacheEntry<T>, codec: OfflineCodec<T>): String =
    buildJsonObject {
        put("format", 1)
        put("writtenAt", entry.writtenAt)
        put("version", entry.version)
        entry.ttlMillis?.let { put("ttlMillis", it) }
        put("payload", codec.encode(entry.value))
    }.toString()

/** 解析并校验缓存记录，再把 payload 交给 codec 还原业务值。 */
internal fun <T> decodeCacheEntry(raw: String, codec: OfflineCodec<T>): OfflineCacheEntry<T> {
    val root = Json.parseToJsonElement(raw) as? JsonObject ?: throw IllegalArgumentException("Invalid cache record")
    if (root.requireLong("format") != 1L) throw IllegalArgumentException("Invalid cache record")
    val ttlMillis = root.optionalLong("ttlMillis")
    if (ttlMillis != null && ttlMillis <= 0) throw IllegalArgumentException("Invalid cache record")
    return OfflineCacheEntry(
        value = codec.decode(root.requireString("payload")),
        writtenAt = root.requireLong("writtenAt"),
        version = root.requireLong("version"),
        ttlMillis = ttlMillis,
    )
}
