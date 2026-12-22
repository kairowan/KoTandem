package io.kotandem.monitoring.otlp.transport

import io.kotandem.monitoring.export.OtlpJsonTransport
import io.kotandem.monitoring.lifecycle.Monitoring
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException

/**
 * Project Name: KoTandem
 * Class Name: OtlpHttpJsonTransport
 * Description: 通过 Ktor HTTP 客户端向 OTLP/HTTP `/v1/traces` 端点发送 JSON 追踪负载。
 */
class OtlpHttpJsonTransport(
    baseUrl: String,
    private val client: HttpClient? = null,
    tracePath: String = "/v1/traces",
    private val requestHeaders: Map<String, String> = emptyMap(),
    timeoutMillis: Long = 10_000,
) : OtlpJsonTransport, AutoCloseable {
    private val ownsClient = client == null
    private val endpoint: String
    private val http: HttpClient

    init {
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) { "Invalid OTLP endpoint" }
        require(tracePath.startsWith("/") && tracePath.none { it == '?' || it == '#' || it.isWhitespace() }) {
            "Invalid OTLP trace path"
        }
        require(timeoutMillis > 0) { "Invalid OTLP timeout" }
        endpoint = baseUrl.trimEnd('/') + tracePath
        http = client ?: HttpClient {
            install(HttpTimeout) { requestTimeoutMillis = timeoutMillis }
        }
    }

    override suspend fun send(payload: String) {
        val response = try {
            http.post(endpoint) {
                contentType(ContentType.Application.Json)
                for ((name, value) in requestHeaders) header(name, value)
                setBody(payload)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw IllegalStateException("OTLP export failed")
        }
        try {
            response.bodyAsText()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The status remains meaningful even when a collector returns an unreadable body.
        }
        if (!response.status.isSuccess()) throw IllegalStateException("OTLP export failed: ${response.status.value}")
    }

    override fun close() {
        if (ownsClient) http.close()
    }
}

/** 立即导出 [Monitoring] 当前的有界追踪快照；周期与重试由调用方调度。 */
suspend fun exportTraceSnapshot(monitoring: Monitoring, transport: OtlpJsonTransport) {
    transport.send(monitoring.exportOtlpJson())
}
