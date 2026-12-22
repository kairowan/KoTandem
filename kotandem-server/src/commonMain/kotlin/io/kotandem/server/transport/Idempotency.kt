package io.kotandem.server.transport

/** 标识已认证身份在租户内对某个过程的一次幂等调用；重试时须保持租户、过程、身份和键不变。 */
data class IdempotencyRequest(
    val procedure: String,
    val principal: String,
    val key: String,
    val tenant: String? = null,
)

/** 保存或重新返回的响应体；[replayed] 为 true 表示没有再次执行处理器。 */
data class IdempotentResponse(val body: String, val replayed: Boolean)

/**
 * 在身份、过程和幂等键组成的作用域内执行写调用，并保存成功响应。
 * 实现须串行化相同作用域的并发调用并与业务写入共享事务边界。
 */
interface IdempotencyStore {
    /**
     * 键首次出现时执行 [call] 并保存响应；已有时直接复用。
     * 同一作用域和请求内容的并发调用只能执行一次，内容不同时抛出 CONFLICT。
     * [call] 抛错或取消时不得保存记录，也不得改变原始异常。
     */
    suspend fun execute(request: IdempotencyRequest, body: String, call: suspend () -> String): IdempotentResponse
}

internal const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
internal const val IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed"

/** 只允许一至 128 个可见 ASCII 字符，防止空白、控制字符和超长键进入持久层。 */
internal fun isValidIdempotencyKey(value: String): Boolean = value.length in 1..128 && value.all { it in '!'..'~' }
