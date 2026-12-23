package io.kotandem.client.transport

import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.websocket.WebSocketException
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlin.text.CharacterCodingException

/** 区分本地传输、超时、编解码和响应限额错误，不参与服务端错误码映射。 */
enum class ClientError(val code: String) {
    NETWORK("network_error"),
    REQUEST_TIMEOUT("request_timeout"),
    CONNECT_TIMEOUT("connect_timeout"),
    SOCKET_TIMEOUT("socket_timeout"),
    SERIALIZATION("serialization_error"),
    RESPONSE_TOO_LARGE("response_too_large"),
    FILE_TRANSFER("file_transfer_error"),
    UNSUPPORTED_ENCODING("unsupported_encoding"),
    BATCH_TOO_LARGE("batch_too_large"),
}

/** 只在消息中公开稳定编码。原始异常可能包含请求地址或响应片段，禁止直接记录。 */
class ClientFailure(val error: ClientError, cause: Throwable? = null) : KoTandemException(error.code, cause)

internal fun Throwable.asClientFailure(): Throwable = when (this) {
    is HttpRequestTimeoutException -> ClientFailure(ClientError.REQUEST_TIMEOUT, this)
    is ConnectTimeoutException -> ClientFailure(ClientError.CONNECT_TIMEOUT, this)
    is SocketTimeoutException -> ClientFailure(ClientError.SOCKET_TIMEOUT, this)
    is CharacterCodingException, is SerializationException -> ClientFailure(ClientError.SERIALIZATION, this)
    is IOException, is WebSocketException -> ClientFailure(ClientError.NETWORK, this)
    else -> this
}

/** 判断传输或服务暂时不可用，写入能否重试还取决于业务幂等约束。 */
fun KoTandemException.isTransient(): Boolean = when (this) {
    is RpcFailure -> error in setOf(RpcError.UNAVAILABLE, RpcError.OVERLOADED, RpcError.DEADLINE_EXCEEDED)
    is ClientFailure -> when (error) {
        ClientError.NETWORK, ClientError.REQUEST_TIMEOUT, ClientError.CONNECT_TIMEOUT, ClientError.SOCKET_TIMEOUT -> true
        ClientError.SERIALIZATION, ClientError.RESPONSE_TOO_LARGE, ClientError.FILE_TRANSFER,
        ClientError.UNSUPPORTED_ENCODING, ClientError.BATCH_TOO_LARGE -> false
    }
    else -> false
}
