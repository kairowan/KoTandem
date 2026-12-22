package io.kotandem.server.application

import io.kotandem.config.source.ServerSettings
import io.kotandem.core.config.Configuration

/**
 * Project Name: KoTandem
 * Class Name: ServerDsl
 * Description: 在启动前以可读 DSL 调整监听地址、端口、请求大小、并发出租户额度与超时值。
 */
class ServerDsl internal constructor(settings: ServerSettings) {
    var host: String = settings.host
    var port: Int = settings.port
    var maxRequestBytes: Int = settings.maxRequestBytes
    var maxRequests: Int = settings.maxRequests
    var maxPendingRequests: Int = settings.maxPendingRequests
    var maxSubscriptions: Int = settings.maxSubscriptions
    var maxSubscriptionsPerUser: Int = settings.maxSubscriptionsPerUser
    var requestTimeoutMillis: Int = settings.requestTimeoutMillis
    var queueTimeoutMillis: Int = settings.queueTimeoutMillis

    internal fun toServerSettings(configuration: Configuration): ServerSettings {
        val environment = configuration.environment.uppercase()
        val values = mapOf(
            "HOST" to host,
            "PORT" to port.toString(),
            "MAX_REQUEST_BYTES" to maxRequestBytes.toString(),
            "MAX_REQUESTS" to maxRequests.toString(),
            "MAX_PENDING_REQUESTS" to maxPendingRequests.toString(),
            "MAX_SUBSCRIPTIONS" to maxSubscriptions.toString(),
            "MAX_SUBSCRIPTIONS_PER_USER" to maxSubscriptionsPerUser.toString(),
            "REQUEST_TIMEOUT_MS" to requestTimeoutMillis.toString(),
            "QUEUE_TIMEOUT_MS" to queueTimeoutMillis.toString(),
        )
        return ServerSettings(
            Configuration { key ->
                when {
                    key == "KOTANDEM_ENV" -> configuration.environment
                    else -> values[key.removePrefix("KOTANDEM_").removePrefix(environment + "_")]
                }
            },
        )
    }
}
