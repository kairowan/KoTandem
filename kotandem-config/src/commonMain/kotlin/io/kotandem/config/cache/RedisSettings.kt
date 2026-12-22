package io.kotandem.config.cache

import io.kotandem.config.source.validHost
import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting

/** 声明 Redis 连接字段，不在共享客户端读取。 */
val redisFields: Map<String, String> = mapOf(
    "redis.enabled" to "REDIS_ENABLED",
    "redis.transport" to "REDIS_TRANSPORT",
    "redis.socket" to "REDIS_SOCKET",
    "redis.host" to "REDIS_HOST",
    "redis.port" to "REDIS_PORT",
    "redis.namespace" to "REDIS_NAMESPACE",
    "redis.password" to "REDIS_PASSWORD",
    "redis.database" to "REDIS_DATABASE",
)

/**
 * Project Name: KoTandem
 * Class Name: RedisSettings
 * Description: 校验启用的缓存连接，确保 Unix 套接字与 TCP 端点互斥，凭证不进入摘要。
 */
class RedisSettings private constructor(source: Configuration) {
    val namespace: String = source["REDIS_NAMESPACE"]?.takeIf { it.matches(Regex("[a-z0-9_-]{1,48}")) }
        ?: throw InvalidSetting("REDIS_NAMESPACE")
    val socket: String? = source["REDIS_SOCKET"]
    val host: String? = source["REDIS_HOST"]
    val port: Int = source.integer("REDIS_PORT", 1..65535, 6379)
    val password: String? = source["REDIS_PASSWORD"]
    val database: Int = source.integer("REDIS_DATABASE", 0..Int.MAX_VALUE, 0)

    init {
        val transport = source["REDIS_TRANSPORT"] ?: if (socket != null) "unix" else "tcp"
        when (transport) {
            "unix" -> {
                if (socket == null || !socket.startsWith('/') || '\u0000' in socket ||
                    socket.encodeToByteArray().size > 103) throw InvalidSetting("REDIS_SOCKET")
                if (host != null || source["REDIS_PORT"] != null) throw InvalidSetting("REDIS_TRANSPORT")
            }
            "tcp" -> {
                if (socket != null) throw InvalidSetting("REDIS_TRANSPORT")
                if (host == null || !validHost(host)) throw InvalidSetting("REDIS_HOST")
            }
            else -> throw InvalidSetting("REDIS_TRANSPORT")
        }
        if (password != null && password.isEmpty()) throw InvalidSetting("REDIS_PASSWORD")
    }

    companion object {
        /** 显式关闭时不读取可选凭证，兼容旧版通过套接字和命名空间启用的配置。 */
        fun from(source: Configuration): RedisSettings? = when (source["REDIS_ENABLED"]) {
            "false" -> null
            "true" -> RedisSettings(source)
            null -> if (redisFields.values.any { source[it] != null }) RedisSettings(source) else null
            else -> throw InvalidSetting("REDIS_ENABLED")
        }
    }
}
