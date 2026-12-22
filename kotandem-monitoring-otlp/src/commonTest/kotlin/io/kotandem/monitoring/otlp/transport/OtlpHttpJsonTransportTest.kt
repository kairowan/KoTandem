package io.kotandem.monitoring.otlp.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: OtlpHttpJsonTransportTest
 * Description: 用 Ktor MockEngine 验证 OTLP/HTTP JSON 的请求结构、失败状态和异常边界。
 */
class OtlpHttpJsonTransportTest {
    @Test
    fun postsJsonPayloadWithConfiguredHeaders() = runTest {
        var url = ""
        var method = ""
        var body = ""
        var contentType = ""
        var authorization = ""
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    url = request.url.toString()
                    method = request.method.value
                    body = request.body.toByteArray().decodeToString()
                    contentType = request.body.contentType?.toString().orEmpty()
                    authorization = request.headers["Authorization"].orEmpty()
                    respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
        try {
            val transport = OtlpHttpJsonTransport(
                baseUrl = "http://collector:4318/",
                client = client,
                requestHeaders = mapOf("Authorization" to "Bearer secret-token"),
            )
            transport.send("""{"resourceSpans":[]}""")
        } finally {
            client.close()
        }
        assertEquals("http://collector:4318/v1/traces", url)
        assertEquals("POST", method)
        assertEquals("""{"resourceSpans":[]}""", body)
        assertEquals("Bearer secret-token", authorization)
        assertEquals("application/json", contentType.substringBefore(';'))
    }

    @Test
    fun nonSuccessResponseFailsWithoutReturningCollectorBody() = runTest {
        val client = HttpClient(MockEngine) {
            engine { addHandler { respond("collector detail", HttpStatusCode.InternalServerError) } }
        }
        try {
            val transport = OtlpHttpJsonTransport("http://collector:4318", client)
            val failure = assertFailsWith<IllegalStateException> { transport.send("{}") }
            assertEquals("OTLP export failed: 500", failure.message)
        } finally {
            client.close()
        }
    }
}
