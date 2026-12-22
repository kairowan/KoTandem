package io.kotandem.contract.response

import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.FieldViolation
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.reflect.KClass

/** 按接口或方法指定共享响应编解码器；类名必须指向无参单例对象。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class ResponseFormat(val codec: KClass<*>)

/** 选用框架内置的标准响应信封。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class StandardResponse

/** 该方法或接口直接返回业务 JSON 或 ErrorBody，不添加信封。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class RawResponse

/** 一次响应包装可读取的关联信息；每次 HTTP 请求独立生成，不进入幂等重放记录。 */
data class ResponseContext(
    val requestId: String,
    val timestamp: Long,
    val procedure: String = "",
)

/**
 * 把业务 JSON 包装为线上的成功/失败格式，并在客户端解包。
 * 实现必须在成功后返回业务值本身，在失败时只处理 [ErrorBody] 中的公开字段。
 */
interface ResponseCodec {
    /** 把已经序列化的业务值包装成响应正文。 */
    fun encodeSuccess(value: JsonElement, context: ResponseContext): String

    /** 把公开错误与字段校验信息包装成响应正文；HTTP 状态码由传输层保留。 */
    fun encodeFailure(error: ErrorBody, context: ResponseContext): String

    /** 从成功正文中取出业务 JSON 值，格式不符时抛出 [SerializationException] 或 [RpcFailure]。 */
    fun decodeSuccess(body: String): JsonElement

    /** 从失败正文中还原公开错误；无法识别时返回 null。 */
    fun decodeFailure(body: String, status: Int): ErrorBody?
}

/** 保持原有线上的业务 JSON 和 ErrorBody，旧 RPC 客户端无需感知包装。 */
object RawResponseCodec : ResponseCodec {
    private val json = Json

    override fun encodeSuccess(value: JsonElement, context: ResponseContext): String = value.toString()

    override fun encodeFailure(error: ErrorBody, context: ResponseContext): String =
        json.encodeToString(ErrorBody.serializer(), error)

    override fun decodeSuccess(body: String): JsonElement = json.parseToJsonElement(body)

    override fun decodeFailure(body: String, status: Int): ErrorBody? = try {
        json.decodeFromString(ErrorBody.serializer(), body)
    } catch (_: SerializationException) {
        null
    }
}

/** 框架内置的通用响应信封；`data` 为 null 时也保留字段。 */
@Serializable
data class ApiResponse<T>(
    val code: Int,
    val message: String,
    val data: T? = null,
    val requestId: String? = null,
    val timestamp: Long? = null,
    val fields: List<FieldViolation> = emptyList(),
)

/** 内置信封使用的数值错误码；0 表示成功，其余与 [RpcError] 一一对应。 */
object StandardResponseCodes {
    /** 返回错误对应的公开数值码，不改变 HTTP 状态码。 */
    fun forError(error: RpcError): Int = when (error) {
        RpcError.INVALID_REQUEST -> 40001
        RpcError.UNAUTHENTICATED -> 40101
        RpcError.FORBIDDEN -> 40301
        RpcError.NOT_FOUND -> 40401
        RpcError.CONFLICT -> 40901
        RpcError.TOO_LARGE -> 41301
        RpcError.UNSUPPORTED_MEDIA -> 41501
        RpcError.RATE_LIMITED -> 42901
        RpcError.INTERNAL -> 50001
        RpcError.OUTCOME_UNKNOWN -> 50002
        RpcError.DEADLINE_EXCEEDED -> 50401
        RpcError.OVERLOADED -> 50301
        RpcError.UNAVAILABLE -> 50302
        RpcError.UNKNOWN -> 50201
    }

    /** 把内置数值错误码还原为稳定错误类型；未知数值返回 null。 */
    fun errorFor(code: Int): RpcError? = RpcError.entries.firstOrNull { forError(it) == code }
}

/** 提供 `code`、`message`、`data`、`requestId`、`timestamp` 的默认响应格式。 */
object StandardResponseCodec : ResponseCodec {
    override fun encodeSuccess(value: JsonElement, context: ResponseContext): String = buildJsonObject {
        put("code", 0)
        put("message", "success")
        put("data", value)
        put("requestId", context.requestId)
        put("timestamp", context.timestamp)
    }.toString()

    override fun encodeFailure(error: ErrorBody, context: ResponseContext): String = buildJsonObject {
        val type = RpcError.entries.firstOrNull { it.code == error.code } ?: RpcError.UNKNOWN
        put("code", StandardResponseCodes.forError(type))
        put("message", error.code)
        put("data", JsonNull)
        put("requestId", context.requestId)
        put("timestamp", context.timestamp)
        if (error.fields.isNotEmpty()) {
            put("fields", buildJsonArray {
                for (field in error.fields) add(buildJsonObject {
                    put("field", field.field)
                    put("code", field.code)
                })
            })
        }
    }.toString()

    override fun decodeSuccess(body: String): JsonElement {
        val envelope = Json.parseToJsonElement(body) as? JsonObject
            ?: throw SerializationException("Response envelope must be a JSON object")
        val code = (envelope["code"] as? JsonPrimitive)?.intOrNull
            ?: throw SerializationException("Response envelope is missing numeric code")
        if (code != 0) {
            val error = StandardResponseCodes.errorFor(code) ?: RpcError.UNKNOWN
            throw RpcFailure(error)
        }
        return envelope["data"] ?: JsonNull
    }

    override fun decodeFailure(body: String, status: Int): ErrorBody? {
        val envelope = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            return null
        } ?: return null
        val code = (envelope["code"] as? JsonPrimitive)?.intOrNull ?: return null
        val fields = (envelope["fields"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { element ->
            val field = element as? JsonObject ?: return@mapNotNull null
            val name = (field["field"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val reason = (field["code"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            FieldViolation(name, reason)
        }.orEmpty()
        val message = (envelope["message"] as? JsonPrimitive)?.content
        val known = StandardResponseCodes.errorFor(code)
        if (known != null && known.status == status && (message == null || message == known.code)) {
            return ErrorBody(known.code, fields)
        }
        if (message != null && message.matches(Regex("[a-z][a-z0-9_]{0,63}")) &&
            (known == null || message != known.code)
        ) {
            return ErrorBody(message, fields)
        }
        return null
    }
}
