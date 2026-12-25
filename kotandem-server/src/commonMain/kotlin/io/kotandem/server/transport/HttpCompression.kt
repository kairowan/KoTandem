package io.kotandem.server.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.rpc.protocol.CborJson
import io.kotandem.rpc.protocol.HttpContentCoding
import io.kotandem.rpc.protocol.HttpContentFormat
import io.kotandem.rpc.protocol.HttpContentNegotiation
import io.kotandem.rpc.protocol.gzipAvailable
import io.kotandem.rpc.protocol.gzipEncode
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText

/**
 * Project Name: KoTandem
 * Class Name: HttpCompression
 * Description: 服务端 JSON RPC 响应的 gzip 协商策略；只压缩成功正文，错误、健康、指标和文件流保持 identity。
 */
data class HttpCompression(
    val enabled: Boolean = true,
    val minimumResponseBytes: Int = 1_024,
    val maximumResponseBytes: Int = 2 * 1024 * 1024,
) {
    init {
        require(minimumResponseBytes >= 0) { "Invalid compression threshold" }
        require(maximumResponseBytes >= minimumResponseBytes) { "Invalid compression limit" }
    }
}

/**
 * 写出 JSON RPC 响应。启用压缩时总是声明 `Vary: Accept-Encoding`，
 * 按 Accept 在 JSON 与 CBOR 之间选择成功和错误正文的编码，默认保持 JSON；
 * 只有状态为 200、正文落入阈值窗口且客户端显式接受 gzip 且平台支持时才压缩成功正文。
 */
internal suspend fun ApplicationCall.respondRpcJson(
    body: String,
    status: Int,
    compression: HttpCompression,
) {
    if (compression.enabled) response.headers.append(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    response.headers.append(HttpHeaders.Vary, HttpHeaders.Accept)
    var format = HttpContentNegotiation.selectResponseFormat(request.headers.getAll(HttpHeaders.Accept))
    // 每个 UTF-16 码元最多占三个 UTF-8 字节。能排除压缩时只让文本响应编码一次。
    if (format == HttpContentFormat.JSON &&
        (!compression.enabled || status != 200 || body.length * 3L < compression.minimumResponseBytes)
    ) {
        respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(status))
        return
    }
    val bytes = if (format == HttpContentFormat.CBOR) {
        try {
            CborJson.encode(responseJson.parseToJsonElement(body))
        } catch (_: IllegalArgumentException) {
            format = HttpContentFormat.JSON
            body.encodeToByteArray()
        }
    } else {
        body.encodeToByteArray()
    }
    val contentType = if (format == HttpContentFormat.CBOR) {
        ContentType.parse(HttpContentFormat.CBOR.mediaType)
    } else {
        ContentType.Application.Json
    }
    val eligible = compression.enabled && status == 200 &&
        bytes.size in compression.minimumResponseBytes..compression.maximumResponseBytes &&
        HttpContentNegotiation.acceptsGzip(request.headers.getAll(HttpHeaders.AcceptEncoding))
    if (eligible) {
        val compressed = gzipEncode(bytes)
        if (compressed != null) {
            response.headers.append(HttpHeaders.ContentEncoding, HttpContentCoding.GZIP.headerValue)
            respondBytes(compressed, contentType, HttpStatusCode.fromValue(status))
            return
        }
    }
    // 大小判断已完成 UTF-8 编码，未压缩的 JSON 与 CBOR 直接复用已有字节。
    respondBytes(bytes, contentType, HttpStatusCode.fromValue(status))
}
