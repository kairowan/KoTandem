package io.kotandem.app.backend.repository

import io.kotandem.cache.codec.CacheCodec
import io.kotandem.cache.policy.Cache
import io.kotandem.cache.policy.CachePolicy
import io.kotandem.cache.policy.TtlJitter
import io.kotandem.cache.store.CacheStore
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.contract.codec.requestJson
import io.kotandem.core.logging.CacheEvent
import io.kotandem.core.logging.EventSink
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.service.repository.UserRepository
import kotlinx.serialization.SerializationException
import kotlin.text.CharacterCodingException

private val profileCodec = object : CacheCodec<UserDto> {
    override fun encode(value: UserDto): ByteArray = requestJson.encodeToString(value).encodeToByteArray()
    override fun decode(bytes: ByteArray): UserDto =
        requestJson.decodeFromString<UserDto>(bytes.decodeToString(throwOnInvalidSequence = true))
}

/** 本地层只缓存已校验的公开资料。共享层保持原有 JSON，允许新旧实例共用。 */
internal fun localProfiles(): Cache<UserDto> = Cache(
    CachePolicy(ttlSeconds = 10, localEntries = 256, jitter = TtlJitter.none),
    profileCodec,
)

/** 读写缓存与事务失效事件共用相同的版本键。 */
internal fun profileKey(id: String, version: String): String = "profile:$id:$version"

/**
 * Project Name: KoTandem
 * Class Name: CachedUsers
 * Description: 按数据库行版本缓存已授权查询的公开资料，写入与订阅始终直接访问数据库。
 */
internal class CachedUsers(
    private val users: VersionedUsers,
    private val cache: CacheStore,
    private val events: EventSink,
    private val local: Cache<UserDto>? = null,
) : UserRepository by users {
    override suspend fun find(id: String): UserDto? {
        val version = users.version(id) ?: return null
        val key = profileKey(id, version)
        local?.get(key)?.let {
            events.record(CacheEvent.HIT)
            return it
        }
        val bytes = try {
            cache.get(key)
        } catch (_: CacheUnavailable) {
            events.record(CacheEvent.FAILURE)
            return users.find(id)
        }
        if (bytes != null) {
            val cached = decode(bytes)
            if (cached != null && cached.id == id) {
                events.record(CacheEvent.HIT)
                local?.put(key, cached)
                return cached
            }
            events.record(CacheEvent.FAILURE)
        }
        events.record(CacheEvent.MISS)
        val (current, profile) = users.versionedUser(id) ?: return null
        val value = profileCodec.encode(profile)
        if (value.size <= 65536) {
            val currentKey = profileKey(id, current)
            local?.put(currentKey, profile)
            try {
                cache.put(currentKey, value, ttlSeconds = 30)
            } catch (_: CacheUnavailable) {
                events.record(CacheEvent.FAILURE)
            }
        }
        return profile
    }

    private fun decode(bytes: ByteArray): UserDto? = try {
        profileCodec.decode(bytes)
    } catch (_: SerializationException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}
