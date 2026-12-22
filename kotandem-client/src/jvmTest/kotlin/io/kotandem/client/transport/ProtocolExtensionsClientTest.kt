package io.kotandem.client.transport

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.rpc.protocol.CborJson
import io.kotandem.rpc.protocol.HttpContentFormat
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receive
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeStringUtf8
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

/**
 * Project Name: KoTandem
 * Class Name: ProtocolExtensionsClientTest
 * Description: 用真实回环引擎验证客户端 gzip 收发与限制，以及 SSE 读取、重连和错误事件。
 */
class ProtocolExtensionsClientTest {
    @Test
    fun clientSendsAndReceivesGzipWithBoundedDecodedResponse() = runBlocking {
        var requestEncoding: String? = null
        var requestBody: String? = null
        var requestAccept: String? = null
        var plainEncoding: String? = null
        var plainAccept: String? = null
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/rpc/v1.test.echo") {
                    requestEncoding = call.request.headers[HttpHeaders.ContentEncoding]
                    requestAccept = call.request.headers[HttpHeaders.AcceptEncoding]
                    val bytes = call.receive<ByteArray>()
                    requestBody = if (requestEncoding == "gzip") gunzip(bytes).decodeToString() else bytes.decodeToString()
                    val response = gzip("246".encodeToByteArray())
                    call.response.headers.append(HttpHeaders.ContentEncoding, "gzip")
                    call.respondBytes(response, ContentType.Application.Json)
                }
                post("/rpc/v1.test.plain") {
                    plainEncoding = call.request.headers[HttpHeaders.ContentEncoding]
                    plainAccept = call.request.headers[HttpHeaders.AcceptEncoding]
                    call.respondText("5")
                }
                post("/rpc/v1.test.bomb") {
                    call.response.headers.append(HttpHeaders.ContentEncoding, "gzip")
                    call.respondBytes(gzip(("\"" + "a".repeat(5_000) + "\"").encodeToByteArray()))
                }
                post("/rpc/v1.test.br") {
                    call.response.headers.append(HttpHeaders.ContentEncoding, "br")
                    call.respondText("5")
                }
            }
        }
        try {
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            val url = "http://127.0.0.1:$port"
            val echo = procedure<Int, Int>("v1.test.echo")
            val plain = procedure<Int, Int>("v1.test.plain")
            KoTandemClient.create(url) {
                token { "good" }
                compression { requestGzipThreshold = 1 }
            }.use { client ->
                assertEquals(246, client.call(echo, 123))
                assertEquals("gzip", requestEncoding)
                assertEquals("gzip", requestAccept)
                assertEquals("123", requestBody)

                assertEquals(5, client.call(plain, 1))
                assertEquals("gzip", plainEncoding)
                assertEquals("gzip", plainAccept)

                val before = plainEncoding
                assertEquals(5, client.call(plain, 2))
                assertEquals(before, plainEncoding)
            }
            val plainNoCompression = procedure<Int, Int>("v1.test.plain")
            KoTandemClient(url) { "good" }.use { client ->
                plainEncoding = null
                assertEquals(5, client.call(plainNoCompression, 1))
                assertNull(plainEncoding)
                assertEquals("gzip", plainAccept)
            }
            KoTandemClient.create(url) {
                token { "good" }
                maxResponseBytes = 64
            }.use { client ->
                val bomb = procedure<Int, Int>("v1.test.bomb")
                val failure = assertFailsWith<ClientFailure> { client.call(bomb, 1) }
                assertEquals(ClientError.RESPONSE_TOO_LARGE, failure.error)
                val unsupported = procedure<Int, Int>("v1.test.br")
                val encoding = assertFailsWith<ClientFailure> { client.call(unsupported, 1) }
                assertEquals(ClientError.UNSUPPORTED_ENCODING, encoding.error)
            }
        } finally {
            server.stopSuspend(0, 2_000)
        }
    }

    @Test
    fun sseReconnectUsesLastEventIdAndErrorEventIsTerminal() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val authorizations = CopyOnWriteArrayList<String>()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/events/v1.test.echo") {
                    val last = call.request.headers["Last-Event-ID"]
                    requests += "after=${call.request.queryParameters["after"]} last=${last ?: "none"}"
                    authorizations += call.request.headers[HttpHeaders.Authorization].orEmpty()
                    call.respondBytesWriter(ContentType.parse("text/event-stream")) {
                        writeStringUtf8("retry: 15\n\n")
                        if (last == null) {
                            writeStringUtf8("id: 1\nevent: delivery\ndata: {\"revision\":1,\"snapshot\":true,\"value\":21}\n\n")
                        } else {
                            writeStringUtf8("id: 2\nevent: delivery\ndata: {\"revision\":2,\"value\":22}\n\n")
                            writeStringUtf8("event: heartbeat\ndata: {}\n\n")
                            writeStringUtf8("id: 3\nevent: delivery\ndata: {\"revision\":3,\"value\":23}\n\n")
                        }
                        flush()
                    }
                }
                get("/events/v1.test.denied") {
                    call.respondBytesWriter(ContentType.parse("text/event-stream")) {
                        writeStringUtf8("event: error\ndata: {\"code\":\"forbidden\"}\n\n")
                        flush()
                    }
                }
            }
        }
        try {
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            val url = "http://127.0.0.1:$port"
            val echo = procedure<Int, Int>("v1.test.echo")
            KoTandemClient(url) { "good" }.use { client ->
                val options = SseOptions().apply {
                    readTimeout = 2.seconds
                    maxReconnects = 3
                    initialReconnectDelay = 10.milliseconds
                }
                val values = withTimeout(10_000) {
                    client.observeEvents(echo, 5, options).take(3).toList()
                }
                assertEquals(listOf(21, 22, 23), values)
                assertEquals(2, requests.size)
                assertEquals("after=null last=none", requests[0])
                assertEquals("after=1 last=1", requests[1])
                assertEquals(listOf("Bearer good", "Bearer good"), authorizations)

                val denied = procedure<Int, Int>("v1.test.denied")
                val failure = withTimeout(10_000) {
                    assertFailsWith<RpcFailure> { client.observeEvents(denied, 1).first() }
                }
                assertEquals(RpcError.FORBIDDEN, failure.error)
            }
        } finally {
            server.stopSuspend(0, 2_000)
        }
    }

    @Test
    fun clientNegotiatesCborWhenConfigured() = runBlocking {
        var requestType: String? = null
        var requestAccept: String? = null
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/rpc/v1.test.cbor") {
                    requestType = call.request.headers[HttpHeaders.ContentType]
                    requestAccept = call.request.headers[HttpHeaders.Accept]
                    val element = CborJson.decode(call.receive<ByteArray>())
                    assertEquals(JsonPrimitive(41), element)
                    call.respondBytes(
                        CborJson.encode(JsonPrimitive(82)),
                        ContentType.parse("application/cbor"),
                    )
                }
            }
        }
        try {
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            val method = procedure<Int, Int>("v1.test.cbor")
            KoTandemClient.create("http://127.0.0.1:$port") {
                token { "good" }
                contentFormat(HttpContentFormat.CBOR)
            }.use { client ->
                assertEquals(82, client.call(method, 41))
                assertEquals("application/cbor", requestType)
                assertEquals("application/cbor", requestAccept)
            }
        } finally {
            server.stopSuspend(0, 2_000)
        }
    }

    private fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(data) }
        out.toByteArray()
    }

    private fun gunzip(data: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
}
