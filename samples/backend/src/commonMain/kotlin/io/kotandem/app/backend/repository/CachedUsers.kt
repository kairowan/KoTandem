package io.kotandem.app.backend.repository

import io.kotandem.cache.store.CacheStore
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.contract.codec.requestJson
import io.kotandem.core.logging.CacheEvent
import io.kotandem.core.logging.EventSink
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.service.repository.UserRepository
import kotlinx.serialization.SerializationException
import kotlin.text.CharacterCodingException

/**
 * Project Name: KoTandem
 * Class Name: CachedUsers
 * Description: 按数据库行版本缓存已授权查询的公开资料，写入与订阅始终直接访问数据库。
 */
internal class CachedUsers(
    private val users: PostgresUsers,
    private val cache: CacheStore,
    private val events: EventSink,
) : UserRepository by users {
    override suspend fun find(id: String): UserDto? {
        val version = users.version(id) ?: return null
        val bytes = try {
            cache.get("profile:$id:$version")
        } catch (_: CacheUnavailable) {
            events.record(CacheEvent.FAILURE)
            return users.find(id)
        }
        if (bytes != null) {
            val cached = decode(bytes)
            if (cached != null && cached.id == id) {
                events.record(CacheEvent.HIT)
                return cached
            }
            events.record(CacheEvent.FAILURE)
        }
        events.record(CacheEvent.MISS)
        val (current, profile) = users.versionedUser(id) ?: return null
        val value = requestJson.encodeToString(profile).encodeToByteArray()
        if (value.size <= 65536) {
            try {
                cache.put("profile:$id:$current", value, ttlSeconds = 30)
            } catch (_: CacheUnavailable) {
                events.record(CacheEvent.FAILURE)
            }
        }
        return profile
    }

    private fun decode(bytes: ByteArray): UserDto? = try {
        requestJson.decodeFromString<UserDto>(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}
