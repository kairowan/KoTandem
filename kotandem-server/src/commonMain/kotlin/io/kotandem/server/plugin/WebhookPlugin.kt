package io.kotandem.server.plugin

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.BusinessError
import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.RouteParameter
import io.kotandem.contract.route.httpRoute
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.core.lifecycle.Services
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.createApplicationPlugin
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.encodeUtf8

/** 外部 Webhook 回调签名不匹配时返回的稳定业务错误（HTTP 401）。 */
object WebhookSignatureError : BusinessError {
    override val code: String = "webhook_signature_invalid"
    override val status: Int = 401
}

/** 外部 Webhook 回调时间戳超出防重放窗口时返回的稳定业务错误（HTTP 400）。 */
object WebhookReplayError : BusinessError {
    override val code: String = "webhook_timestamp_expired"
    override val status: Int = 400
}

/** 外部第三方 Webhook 回调的标准请求包络，便于统一做 HMAC 验签、防重放与幂等去重。 */
@Serializable
data class WebhookEnvelope(
    val eventId: String,
    val timestampSeconds: Long,
    val signature: String,
    val payload: String,
)

/** Webhook 端点返回给第三方服务商的确认响应。 */
@Serializable
data class WebhookAck(
    val accepted: Boolean,
    val duplicate: Boolean = false,
)

/** HTTP POST 正文绑定的内部包装体，让外部服务商可直接提交 `WebhookEnvelope` JSON 正文。 */
@Serializable
internal data class WebhookHttpRequest(val envelope: WebhookEnvelope)

/**
 * 面向外部第三方回调（Stripe、GitHub、支付/IM 通知等）的纯跨平台安全校验器：
 * 使用 Okio 跨平台 HMAC-SHA256、常数时间字节比对、时间戳防重放窗口与有界事件幂等去重。
 */
class WebhookVerifier(
    secret: String,
    private val toleranceSeconds: Long = 300L,
    private val maxRememberedEvents: Int = 4096,
    private val nowSeconds: () -> Long = { Clock.System.now().epochSeconds },
) {
    init {
        require(secret.length >= 16) { "Webhook secret must be at least 16 characters" }
        require(toleranceSeconds in 1L..86_400L) { "Invalid webhook replay tolerance" }
        require(maxRememberedEvents > 0) { "Invalid webhook dedup capacity" }
    }

    private val secretKey = secret.encodeUtf8()
    private val mutex = Mutex()
    private val seenSet = HashSet<String>()
    private val seenOrder = ArrayDeque<String>()

    /** 计算标准 `HMAC-SHA256("$timestampSeconds.$payload", secret)` 小写十六进制签名。 */
    fun computeSignature(timestampSeconds: Long, payload: String): String =
        "$timestampSeconds.$payload".encodeUtf8().hmacSha256(secretKey).hex()

    /**
     * 校验时间戳窗口、常数时间比对签名并登记事件 ID 幂等去重。
     * 返回 `true` 表示首次合法事件需执行业务处理；返回 `false` 表示已处理过的重复事件，应直接幂等确认。
     */
    suspend fun verifyAndMark(envelope: WebhookEnvelope): Boolean {
        if (envelope.eventId.isBlank() || envelope.eventId.length > 128) {
            throw BusinessException(WebhookSignatureError)
        }
        val skew = abs(nowSeconds() - envelope.timestampSeconds)
        if (skew > toleranceSeconds) {
            throw BusinessException(WebhookReplayError)
        }
        val expected = computeSignature(envelope.timestampSeconds, envelope.payload)
        val provided = envelope.signature.trim().lowercase()
        if (!constantTimeEquals(expected, provided)) {
            throw BusinessException(WebhookSignatureError)
        }
        return mutex.withLock {
            if (!seenSet.add(envelope.eventId)) return@withLock false
            seenOrder.addLast(envelope.eventId)
            while (seenOrder.size > maxRememberedEvents) {
                val evicted = seenOrder.removeFirst()
                seenSet.remove(evicted)
            }
            true
        }
    }
}

/**
 * 一行构建受保护的外部第三方 Webhook 接入插件：
 * 自动声明密钥配置白名单、离线预检路径与密钥强度、注入 [WebhookVerifier] 并挂载 `POST <path>` 路由，
 * 业务回调仅在验签通过且非重复事件时触发。
 */
fun webhookPlugin(
    id: String,
    path: String,
    secretConfigPath: String,
    secretSettingKey: String,
    toleranceSeconds: Long = 300L,
    maxRememberedEvents: Int = 4096,
    nowSeconds: () -> Long = { Clock.System.now().epochSeconds },
    onEvent: suspend (WebhookEnvelope, Services) -> Unit,
): ApplicationPlugin<Unit> {
    val verifierKey = ModuleKey<WebhookVerifier>("webhook.verifier.$id")
    val procedureName = "kotandem.webhook." + id.lowercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
    return createApplicationPlugin(
        id = id,
        configFields = mapOf(secretConfigPath to secretSettingKey),
    ) {
        validate { cfg, _ ->
            val reserved = path == "/health" || path.startsWith("/health/") || path == "/ready" || path == "/metrics" ||
                path == "/rpc" || path.startsWith("/rpc/") || path == "/events" || path.startsWith("/events/") ||
                path == "/sync" || path.startsWith("/sync/")
            if (!path.startsWith("/") || reserved || path.any { it.isWhitespace() || it.isISOControl() }) {
                throw InvalidSetting("WEBHOOK_PATH")
            }
            val secret = cfg[secretSettingKey]
            if (secret == null || secret.length < 16) throw InvalidSetting(secretSettingKey)
        }
        val capturedConfiguration = configuration
        modules {
            provide(verifierKey) {
                WebhookVerifier(
                    secret = capturedConfiguration[secretSettingKey]!!,
                    toleranceSeconds = toleranceSeconds,
                    maxRememberedEvents = maxRememberedEvents,
                    nowSeconds = nowSeconds,
                )
            }
        }
        routes { services ->
            val endpoint = procedure<WebhookHttpRequest, WebhookAck>(
                name = procedureName,
                policy = RpcMethodPolicy(anonymous = true),
                route = httpRoute(
                    HttpMethod.POST,
                    path,
                    RouteParameter("envelope", ParameterLocation.BODY, "envelope"),
                ),
            )
            bindPublic(endpoint) { request ->
                val fresh = services[verifierKey].verifyAndMark(request.envelope)
                if (fresh) onEvent(request.envelope, services)
                WebhookAck(accepted = true, duplicate = !fresh)
            }
        }
    }
}

private fun constantTimeEquals(a: String, b: String): Boolean {
    val left = a.encodeToByteArray()
    val right = b.encodeToByteArray()
    if (left.size != right.size) return false
    var diff = 0
    for (index in left.indices) {
        diff = diff or (left[index].toInt() xor right[index].toInt())
    }
    return diff == 0
}
