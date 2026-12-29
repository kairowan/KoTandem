package io.kotandem.client.transport

import io.kotandem.file.store.S3FileStorage
import io.kotandem.file.store.S3HttpRequest
import io.kotandem.file.store.S3HttpResponse
import io.kotandem.file.store.S3HttpTransport
import io.kotandem.file.store.S3StorageConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpMethod
import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: KtorS3HttpTransport
 * Description: 基于 Ktor HttpClient 的全平台 S3 兼容 HTTP 传输实现，供 JVM 与 Kotlin/Native 无 JVM SDK 直连 S3 / R2 / MinIO。
 *
 * 调用方拥有 [httpClient] 生命周期；本传输透传已签名的请求头与字节正文，不对非 2xx 状态自动抛异常，
 * 交由 [S3FileStorage] 精确区分 404、416 与其他错误状态。
 */
class KtorS3HttpTransport(private val httpClient: HttpClient) : S3HttpTransport {
    override suspend fun execute(request: S3HttpRequest): S3HttpResponse {
        val response = httpClient.request(request.url) {
            method = HttpMethod.parse(request.method)
            for ((name, value) in request.headers) {
                if (!name.equals("Host", ignoreCase = true) && !name.equals("Content-Length", ignoreCase = true)) {
                    headers.append(name, value)
                }
            }
            if (request.body != null) {
                setBody(request.body)
            }
        }
        val responseHeaders = linkedMapOf<String, String>()
        response.headers.forEach { key, values ->
            if (values.isNotEmpty()) responseHeaders[key] = values.first()
        }
        return S3HttpResponse(
            status = response.status.value,
            headers = responseHeaders,
            body = response.readRawBytes(),
        )
    }
}

/** 使用已有 Ktor [HttpClient] 快速构造全平台 [S3FileStorage] 实例。 */
fun s3FileStorage(
    config: S3StorageConfig,
    httpClient: HttpClient,
    clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): S3FileStorage = S3FileStorage(
    config = config,
    transport = KtorS3HttpTransport(httpClient),
    clock = clock,
)
