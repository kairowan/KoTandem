package io.kotandem.server.transport

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.RequestConnectionPoint
import io.ktor.http.cio.CIOHeaders
import io.ktor.http.cio.Request
import io.ktor.http.cio.encodeChunked
import io.ktor.http.content.OutgoingContent
import io.ktor.http.parseQueryString
import io.ktor.server.application.Application
import io.ktor.server.cio.backend.ServerRequestScope
import io.ktor.server.engine.BaseApplicationCall
import io.ktor.server.engine.BaseApplicationRequest
import io.ktor.server.engine.BaseApplicationResponse
import io.ktor.server.request.RequestCookies
import io.ktor.server.response.ResponseHeaders
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.io.writeString

/** 绑定单个 HTTP 请求的管线、输入通道和有序响应通道。 */
internal class NativeCall(
    application: Application,
    raw: Request,
    requestUri: String,
    scope: ServerRequestScope,
    port: Int,
    loop: CoroutineDispatcher,
) : BaseApplicationCall(application) {
    override val coroutineContext = scope.coroutineContext
    private val addresses = coroutineContext[Endpoints]
    override val request = object : BaseApplicationRequest(this) {
        override val engineHeaders = CIOHeaders(raw.headers)
        override val engineReceiveChannel = scope.input
        override val cookies by lazy { RequestCookies(this) }
        override val local = object : RequestConnectionPoint {
            override val version = raw.version.toString()
            override val uri = requestUri
            override val method = raw.method
            override val scheme = "http"
            override val localPort = port
            override val serverPort = port
            override val localHost = addresses?.local ?: "127.0.0.1"
            override val localAddress = localHost
            override val serverHost = localHost
            override val remoteHost = addresses?.remote ?: localHost
            override val remoteAddress = remoteHost
            override val remotePort = addresses?.port ?: 0
            @Deprecated("Use localPort")
            override val port = localPort
            @Deprecated("Use localHost")
            override val host = localHost
        }
        override val queryParameters by lazy { query(true) }
        override val rawQueryParameters by lazy { query(false) }
        private fun query(decode: Boolean): Parameters {
            val index = local.uri.indexOf('?')
            return if (index < 0) Parameters.Empty else parseQueryString(local.uri, index + 1, decode = decode)
        }
    }
    override val response: BaseApplicationResponse = ProbeResponse(this, scope, loop)

    init {
        putResponseAttribute()
    }
}

/** 按响应类型写出固定正文、分块事件流或 WebSocket 升级握手。 */
private class ProbeResponse(
    call: NativeCall,
    private val scope: ServerRequestScope,
    private val loop: CoroutineDispatcher,
) : BaseApplicationResponse(call) {
    private val output = scope.output
    private val head = call.request.local.method == io.ktor.http.HttpMethod.Head
    private val declaredLength: Long? get() = headers[HttpHeaders.ContentLength]?.toLong()
    private var encoder: Job? = null

    // ResponseHeaders.append 已校验名称和值。按写入顺序保留同名字段，避免为每个字段分配列表。
    private val fields = ArrayList<String>(16)
    override val headers = object : ResponseHeaders() {
        override fun engineAppendHeader(name: String, value: String) {
            // 文件 HEAD 路由与 NoContent 均可声明同一长度，线上只发送一次。
            if (head && name.equals(HttpHeaders.ContentLength, ignoreCase = true) && get(name) == value) return
            fields.add(name)
            fields.add(value)
        }

        override fun get(name: String): String? {
            for (i in fields.indices step 2) if (fields[i].equals(name, ignoreCase = true)) return fields[i + 1]
            return null
        }

        override fun getEngineHeaderNames() = (fields.indices step 2).map { fields[it] }.distinctBy { it.lowercase() }

        override fun getEngineHeaderValues(name: String) = buildList {
            for (i in fields.indices step 2) if (fields[i].equals(name, ignoreCase = true)) add(fields[i + 1])
        }
    }

    override fun setStatus(statusCode: HttpStatusCode) = Unit

    override suspend fun respondFromBytes(bytes: ByteArray) {
        writeHeaders(bytes.size.toLong())
        if (!head) output.writeFully(bytes) else output.flush()
    }

    override suspend fun respondNoContent(content: OutgoingContent.NoContent) {
        writeHeaders(if (head) declaredLength ?: 0L else 0L)
        output.flush()
    }

    @OptIn(io.ktor.utils.io.InternalAPI::class)
    private fun writeHeaders(length: Long?, chunked: Boolean = false) {
        var transfer = false
        var hasLength = false
        for (i in fields.indices step 2) {
            val name = fields[i]
            if (name.equals(HttpHeaders.TransferEncoding, ignoreCase = true)) {
                check(chunked && !transfer && fields[i + 1].equals("chunked", ignoreCase = true))
                transfer = true
            }
            if (name.equals(HttpHeaders.ContentLength, ignoreCase = true)) {
                check(length != null && !hasLength && fields[i + 1].toLong() == length)
                hasLength = true
            }
        }
        check(transfer == chunked)
        if (length != null && !hasLength) headers.append(HttpHeaders.ContentLength, length.toString(), safeOnly = false)
        val buffer = output.writeBuffer
        buffer.writeString("HTTP/1.1 ${status()}\r\n")
        for (i in fields.indices step 2) {
            buffer.writeString(fields[i])
            buffer.writeString(": ")
            buffer.writeString(fields[i + 1])
            buffer.writeString("\r\n")
        }
        buffer.writeString("\r\n")
    }

    override suspend fun respondOutgoingContent(content: OutgoingContent) {
        if (content !is OutgoingContent.ProtocolUpgrade) scope.upgraded?.complete(false)
        try {
            super.respondOutgoingContent(content)
            // 等待结束分块发送完毕，避免外层管线提早关闭响应。
            encoder?.join()
        } finally {
            encoder?.cancel()
        }
    }

    override suspend fun responseChannel(): ByteWriteChannel {
        val length = declaredLength
        if (length != null) {
            writeHeaders(length)
            output.flush()
            return output
        }
        writeHeaders(null, chunked = true)
        output.flush()
        val body = ByteChannel()
        encoder = scope.launch(loop) { encodeChunked(output, body) }
        return body
    }

    override suspend fun respondUpgrade(upgrade: OutgoingContent.ProtocolUpgrade) {
        check(status() == HttpStatusCode.SwitchingProtocols && scope.upgraded?.complete(true) == true)
        try {
            writeHeaders(null)
            output.flush()
            upgrade.upgrade(scope.input, output, loop, Dispatchers.Default).join()
        } finally {
            scope.input.cancel(null)
            output.flushAndClose()
        }
    }
}
