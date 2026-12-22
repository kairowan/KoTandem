package io.kotandem.monitoring.export

/**
 * Project Name: KoTandem
 * Class Name: OtlpJsonTransport
 * Description: 把已编码的 OTLP JSON 负载交给外部采集器的端口；本模块不提供网络实现。
 *
 * 实现负责发送（例如向 OTLP/HTTP 的 `/v1/traces` POST `application/json`）、TLS、认证、超时与重试，
 * 失败时抛出异常。gRPC 传输使用 protobuf，不直接复用此 JSON 负载。出口不得记录负载或请求头。
 */
fun interface OtlpJsonTransport {
    /** 发送完整的 OTLP JSON ExportTraceServiceRequest；不返回响应正文，投递失败时抛出异常。 */
    suspend fun send(payload: String)
}
