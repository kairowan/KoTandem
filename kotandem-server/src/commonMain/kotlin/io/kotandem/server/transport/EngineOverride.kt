package io.kotandem.server.transport

import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.utils.io.InternalAPI
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 为显式注入的引擎提供正式 RPC 分派器，安装发生在监听之前。 */
@InternalAPI
class EngineOverride(
    internal val factory: ApplicationEngineFactory<*, *>,
    internal val installRpc: ((DirectRpc) -> Unit)? = null,
) : AbstractCoroutineContextElement(Key) {
    /**
     * Project Name: KoTandem
     * Class Name: Key
     * Description: 定位本次启动的独立引擎工厂。
     */
    companion object Key : CoroutineContext.Key<EngineOverride>
}

/** 仅处理已完整校验帧边界、无协商扩展的单次 JSON 请求。返回 false 时原字节必须交还通用管线。 */
@InternalAPI
fun interface DirectRpc {
    suspend fun dispatch(
        procedure: String,
        authorization: String,
        idempotencyKey: String?,
        input: suspend () -> String?,
        size: Int,
        reply: DirectReply,
    ): Boolean
}

/** 在请求所属线程写出一次 identity JSON 响应，保留认证、追踪、重放和协商标记。 */
@InternalAPI
fun interface DirectReply {
    suspend fun send(status: String, requestId: String, traceId: String, replayed: Boolean, varyEncoding: Boolean, json: String)
}
