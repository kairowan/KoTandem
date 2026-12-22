package io.kotandem.rpc.protocol

/**
 * Project Name: KoTandem
 * Class Name: RpcHeaders
 * Description: 客户端和服务端共享的请求关联头名称，值只包含有界稳定标识，不传递凭证。
 */
object RpcHeaders {
    const val REQUEST_ID = "X-Request-Id"
    const val TRACE_ID = "X-Trace-Id"
    const val TIMEOUT_MILLIS = "X-Request-Timeout-Ms"
    const val TRACEPARENT = "traceparent"
    const val TENANT_ID = "X-Tenant-Id"
}
