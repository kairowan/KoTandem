package io.kotandem.client.transport

import io.kotandem.core.context.RequestContext
import io.kotandem.rpc.protocol.RpcHeaders
import kotlinx.coroutines.currentCoroutineContext

/** 单次网络尝试的视图；插件只能增加非保留请求头，不能替换身份或请求关联头。 */
class ClientRequest internal constructor(
    val context: RequestContext,
    val procedure: String,
    val attempt: Int,
) {
    internal val extraHeaders = linkedMapOf<String, String>()

    /** 添加自定义请求头；名称或值含换行、身份头或超限时立即拒绝。 */
    fun header(name: String, value: String) {
        require(name.matches(Regex("[A-Za-z0-9-]{1,64}")) && name.lowercase() !in reservedHeaders) {
            "Invalid or reserved client header"
        }
        require(value.length in 1..2048 && value.none { it == '\r' || it == '\n' || it.isISOControl() }) {
            "Invalid client header value"
        }
        extraHeaders[name] = value
    }
}

/** 传输层返回的有界响应，插件可透传、替换或提前形成公开响应。 */
class ClientResponse(val status: Int, val body: String)

/**
 * Project Name: KoTandem
 * Class Name: ClientPlugin
 * Description: 在每次网络尝试前后执行可信的应用扩展，不改变框架的认证、取消和重试边界。
 */
fun interface ClientPlugin {
    /** 调用 [next] 发出实际请求；异常和取消按原样传播，是否重试由框架的重试策略判断。 */
    suspend fun intercept(request: ClientRequest, next: suspend () -> ClientResponse): ClientResponse
}

private val reservedHeaders = setOf(
    "authorization", "content-type", "idempotency-key",
    "accept", "accept-encoding", "content-encoding",
    RpcHeaders.REQUEST_ID.lowercase(), RpcHeaders.TRACE_ID.lowercase(), RpcHeaders.TIMEOUT_MILLIS.lowercase(),
    RpcHeaders.TRACEPARENT, RpcHeaders.TENANT_ID.lowercase(),
)
