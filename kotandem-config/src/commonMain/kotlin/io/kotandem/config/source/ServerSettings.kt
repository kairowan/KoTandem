package io.kotandem.config.source

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting

/**
 * Project Name: KoTandem
 * Class Name: ServerSettings
 * Description: 在创建插件或网络资源前校验监听地址、端口与请求大小。
 */
class ServerSettings(source: Configuration, portArgument: String? = null) {
    val host: String = source["HOST"] ?: "127.0.0.1"
    val port: Int = source.integer("PORT", 0..65535, if (source.environment == "test") 0 else 8080, portArgument)
    val maxRequestBytes: Int = source.integer("MAX_REQUEST_BYTES", 1..16_777_216, 65536)
    val maxRequests: Int = source.integer("MAX_REQUESTS", 1..1_000_000, 256)
    val maxPendingRequests: Int = source.integer("MAX_PENDING_REQUESTS", 0..1_000_000, 128)
    val maxSubscriptions: Int = source.integer("MAX_SUBSCRIPTIONS", 1..1_000_000, 1_000)
    val maxSubscriptionsPerUser: Int = source.integer("MAX_SUBSCRIPTIONS_PER_USER", 1..1_000_000, 5)
    val requestTimeoutMillis: Int = source.integer("REQUEST_TIMEOUT_MS", 1..2_147_483_647, 10_000)
    val queueTimeoutMillis: Int = source.integer("QUEUE_TIMEOUT_MS", 0..2_147_483_647, 500)

    init {
        if (!validHost(host)) throw InvalidSetting("HOST")
    }
}

/** 接受 IPv4 或 DNS 名，阻止端口、路径和凭证混入主机字段。 */
fun validHost(host: String): Boolean {
    if (host.length !in 1..253) return false
    val parts = host.split('.')
    if (host.all { it in '0'..'9' || it == '.' }) {
        return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it }
    }
    val label = Regex("[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
    return parts.all { label.matches(it) }
}

/** 仅本地开发和测试允许使用演示令牌。 */
fun Configuration.demoToken(server: ServerSettings): String {
    if (environment == "production" || server.host !in setOf("127.0.0.1", "localhost")) throw InvalidSetting("AUTH")
    return this["TOKEN"]?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{32,128}")) } ?: throw InvalidSetting("TOKEN")
}
