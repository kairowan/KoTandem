package io.kotandem.client.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.core.context.RequestContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: ClientPolicyTest
 * Description: 验证共享策略驱动只读重试、幂等键复用、请求插件和保留头保护。
 */
class ClientPolicyTest {
    @Test
    fun readOnlyPolicyEnablesRetryWithoutDeploymentMethodLists() = runTest {
        var attempts = 0
        val method = procedure<Int, Int>("v1.test.read", RpcMethodPolicy(readOnly = true))
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    attempts++
                    if (attempts == 1) {
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    }
                    else respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create("https://example.com", shared) {}.use { client ->
                assertEquals(7, client.call(method, 1))
            }
        }
        assertEquals(2, attempts)
    }

    @Test
    fun idempotentPolicyReusesOneGeneratedKeyAcrossRetries() = runTest {
        var attempts = 0
        val keys = mutableListOf<String>()
        val method = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    keys.add(assertNotNull(request.headers["Idempotency-Key"]))
                    if (attempts == 1) {
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    }
                    else respond("42")
                }
            }
        }.use { shared ->
            KoTandemClient.create("https://example.com", shared) {}.use { client ->
                assertEquals(42, client.call(method, 1))
            }
        }
        assertEquals(2, attempts)
        assertEquals(1, keys.distinct().size)
    }

    @Test
    fun pluginSeesEachAttemptWithStableRequestContextAndCanAddHeaders() = runTest {
        val seenAttempts = mutableListOf<Int>()
        val seenRequests = mutableListOf<String>()
        val seenTraces = mutableListOf<String>()
        var attempts = 0
        val method = procedure<Int, Int>("v1.test.read", RpcMethodPolicy(readOnly = true))
        val plugin = ClientPlugin { request, next ->
            seenAttempts.add(request.attempt)
            seenRequests.add(request.context.requestId)
            seenTraces.add(request.context.traceId)
            request.header("X-Plugin", "enabled")
            next()
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    assertEquals("enabled", request.headers["X-Plugin"])
                    attempts++
                    if (attempts == 1) {
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    }
                    else respond("1")
                }
            }
        }.use { shared ->
            KoTandemClient.create("https://example.com", shared) {
                plugin(plugin)
            }.use { client ->
                assertEquals(1, client.call(method, 1))
            }
        }
        assertEquals(listOf(1, 2), seenAttempts)
        assertEquals(1, seenRequests.distinct().size)
        assertEquals(1, seenTraces.distinct().size)
    }

    @Test
    fun pluginCannotReplaceIdentityOrCorrelationHeaders() {
        val request = ClientRequest(
            RequestContext("request", "trace", null, "v1.test.read"),
            "v1.test.read",
            1,
        )
        for (name in listOf(
            "Authorization", "X-Request-Id", "X-Trace-Id", "traceparent", "Idempotency-Key", "Content-Type",
        )) {
            assertFailsWith<IllegalArgumentException> { request.header(name, "value") }
        }
        assertFailsWith<IllegalArgumentException> { request.header("X-Test", "line\r\nbreak") }
        request.header("X-Test", "enabled")
        assertEquals("enabled", request.extraHeaders["X-Test"])
    }
}
