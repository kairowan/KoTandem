package io.kotandem.rpc.protocol

import io.kotandem.contract.error.ErrorBody
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** 批量调用中的一项；[body] 是单次 RPC 原始 JSON 正文，[idempotencyKey] 按单次调用规则校验。 */
@Serializable
data class RpcBatchItem(
    val procedure: String,
    val body: JsonElement,
    val id: String? = null,
    val idempotencyKey: String? = null,
)

/** 批量调用的单项结果；[status] 为该项若单独请求时的 HTTP 状态，[body] 与 [error] 二选一。 */
@Serializable
data class RpcBatchItemResult(
    val id: String? = null,
    val status: Int,
    val body: JsonElement? = null,
    val error: ErrorBody? = null,
    val replayed: Boolean = false,
)

/** 批量端点按请求数组顺序返回的结果集合，最后一项解析失败也会保留对应位置。 */
@Serializable
data class RpcBatchResponse(val results: List<RpcBatchItemResult>)

/** 批量 RPC 的稳定路径、单项上限与标识规则，服端和客户端共用同一份常量。 */
object RpcBatchProtocol {
    const val PATH: String = "/rpc/batch"
    const val DEFAULT_MAX_ITEMS: Int = 32
    const val MAX_ID_LENGTH: Int = 128

    /** 空标识允许保留为 null；显式标识限制为有界可见 ASCII，避免进入日志和回包时不可控。 */
    fun isValidId(value: String): Boolean = value.length in 1..MAX_ID_LENGTH && value.all { it in '!'..'~' }
}
