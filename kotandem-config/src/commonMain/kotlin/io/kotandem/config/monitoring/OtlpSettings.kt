package io.kotandem.config.monitoring

import io.kotandem.core.config.Configuration
import io.kotandem.core.config.InvalidSetting

/** 声明 OTLP/HTTP 导出配置字段；端点未设置时不启用网络导出。 */
val otlpFields: Map<String, String> = mapOf(
    "monitoring.otlp.endpoint" to "OTLP_ENDPOINT",
    "monitoring.otlp.intervalMillis" to "OTLP_INTERVAL_MS",
    "monitoring.otlp.queueCapacity" to "OTLP_QUEUE_CAPACITY",
    "monitoring.otlp.maxAttempts" to "OTLP_MAX_ATTEMPTS",
    "monitoring.otlp.retryBackoffMillis" to "OTLP_RETRY_BACKOFF_MS",
    "monitoring.otlp.maxRetryBackoffMillis" to "OTLP_MAX_RETRY_BACKOFF_MS",
    "monitoring.otlp.shutdownTimeoutMillis" to "OTLP_SHUTDOWN_TIMEOUT_MS",
)

/**
 * Project Name: KoTandem
 * Class Name: OtlpSettings
 * Description: 校验 OTLP/HTTP 端点、导出间隔、有界队列和重试关闭预算，不包含认证请求头。
 */
class OtlpSettings private constructor(
    val endpoint: String,
    val intervalMillis: Long,
    val queueCapacity: Int,
    val maxAttempts: Int,
    val retryBackoffMillis: Long,
    val maxRetryBackoffMillis: Long,
    val shutdownTimeoutMillis: Long,
) {
    companion object {
        /** 端点缺失且其余字段也未设置时返回空；其余字段出现而缺端点属于配置错误。 */
        fun from(source: Configuration): OtlpSettings? {
            val endpoint = source["OTLP_ENDPOINT"]
            if (endpoint == null) {
                if (otlpFields.values.any { it != "OTLP_ENDPOINT" && source[it] != null }) {
                    throw InvalidSetting("OTLP_ENDPOINT")
                }
                return null
            }
            if (!(endpoint.startsWith("http://") || endpoint.startsWith("https://")) ||
                endpoint.any { it.isWhitespace() || it.code < 0x20 } || endpoint.length > 2048) {
                throw InvalidSetting("OTLP_ENDPOINT")
            }
            return OtlpSettings(
                endpoint = endpoint,
                intervalMillis = source.integer("OTLP_INTERVAL_MS", 1..3_600_000, 15_000).toLong(),
                queueCapacity = source.integer("OTLP_QUEUE_CAPACITY", 1..1024, 8),
                maxAttempts = source.integer("OTLP_MAX_ATTEMPTS", 1..16, 3),
                retryBackoffMillis = source.integer("OTLP_RETRY_BACKOFF_MS", 0..60_000, 250).toLong(),
                maxRetryBackoffMillis = source.integer("OTLP_MAX_RETRY_BACKOFF_MS", 0..60_000, 5_000).toLong(),
                shutdownTimeoutMillis = source.integer("OTLP_SHUTDOWN_TIMEOUT_MS", 1..60_000, 5_000).toLong(),
            ).also { settings ->
                if (settings.maxRetryBackoffMillis < settings.retryBackoffMillis) {
                    throw InvalidSetting("OTLP_MAX_RETRY_BACKOFF_MS")
                }
            }
        }

    }
}
