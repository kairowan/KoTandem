package io.kotandem.rpc.call

/**
 * Project Name: KoTandem
 * Class Name: RpcResponse
 * Description: 承载一次 RPC 分派返回或拦截器提前形成的 JSON 响应体。
 *
 * 拦截器短路时必须返回合法 JSON，服务端按普通成功响应编码发送。
 */
data class RpcResponse(val body: String)
