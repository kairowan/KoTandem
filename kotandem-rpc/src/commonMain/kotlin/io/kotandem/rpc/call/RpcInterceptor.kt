package io.kotandem.rpc.call

import io.kotandem.core.context.RequestContext

/**
 * Project Name: KoTandem
 * Class Name: RpcInterceptor
 * Description: 包裹已经完成认证的请求，可读取上下文并决定继续、替换或提前返回响应。
 *
 * 认证和路由存在性由框架在拦截器外检查。不调用 next 即短路业务处理，
 * 此时必须自行返回合法 JSON 响应体。
 */
fun interface RpcInterceptor {
    /** 调用 [next] 继续请求链并取得内层响应；也可不调用而直接返回自己的响应体。 */
    suspend fun intercept(context: RequestContext, next: suspend () -> RpcResponse): RpcResponse
}
