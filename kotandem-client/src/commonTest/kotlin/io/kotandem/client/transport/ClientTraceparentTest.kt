package io.kotandem.client.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.Traceparent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Project Name: KoTandem
 * Class Name: ClientTraceparentTest
 * Description: 验证客户端出站 traceparent 与请求、追踪标识一致，并保留旧 X-Trace-Id 兼容。
 */
class ClientTraceparentTest {
    private val base = "https://example.com"
    private val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"

    @Test
    fun traceparentLinksTraceIdAndUsesAFreshSpanPerAttempt() = runTest {
        val method = procedure<Int, Int>("v1.test.read", RpcMethodPolicy(readOnly = true))
        val parent = RequestContext(requestId = "parent-request", traceId = traceId, procedure = method.name)
        val requestIds = mutableListOf<String>()
        val spans = mutableListOf<String>()
        var attempts = 0
        val plugin = ClientPlugin { request, next ->
            assertEquals(traceId, request.context.traceId)
            requestIds.add(request.context.requestId)
            next()
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    val traceparent = assertNotNull(request.headers[RpcHeaders.TRACEPARENT])
                    val parsed = assertNotNull(Traceparent.parse(traceparent))
                    assertEquals("00", parsed.version)
                    assertTrue(parsed.sampled)
                    assertEquals(traceId, parsed.traceId)
                    assertEquals(traceId, request.headers[RpcHeaders.TRACE_ID])
                    assertEquals(parsed.traceId, request.headers[RpcHeaders.TRACE_ID])
                    assertEquals(requestIds.last(), request.headers[RpcHeaders.REQUEST_ID])
                    spans.add(parsed.parentId)
                    if (attempts == 1) {
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond("7")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                plugin(plugin)
                retry { initialDelay = 1.milliseconds }
            }.use { client ->
                withRequestContext(parent) {
                    assertEquals(7, client.call(method, 1))
                }
            }
        }
        assertEquals(2, attempts)
        assertEquals(2, requestIds.size)
        assertEquals(1, requestIds.distinct().size)
        assertTrue(requestIds.all { it != parent.requestId })
        assertEquals(2, spans.distinct().size)
        for (span in spans) {
            assertTrue(span.matches(Regex("[0-9a-f]{16}")))
            assertTrue(span.any { it != '0' })
        }
    }

    @Test
    fun generatedTraceIdsProduceValidTraceparentHeaders() = runTest {
        val method = procedure<Int, Int>("v1.test.plain")
        var seen = false
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val outboundTrace = assertNotNull(request.headers[RpcHeaders.TRACE_ID])
                    val parsed = assertNotNull(Traceparent.parse(assertNotNull(request.headers[RpcHeaders.TRACEPARENT])))
                    assertEquals(outboundTrace, parsed.traceId)
                    seen = true
                    respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {}.use { client ->
                assertEquals(7, client.call(method, 1))
            }
        }
        assertTrue(seen)
    }

    @Test
    fun nonW3cTraceIdsOmitTraceparentButKeepLegacyTraceHeader() = runTest {
        val method = procedure<Int, Int>("v1.test.plain")
        val traceIds = listOf("trace-1", "4BF92F3577B34DA6A3CE929D0E0E4736", "0".repeat(32), "short")
        val seen = mutableListOf<String>()
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val outboundTrace = assertNotNull(request.headers[RpcHeaders.TRACE_ID])
                    assertNull(request.headers[RpcHeaders.TRACEPARENT])
                    assertNotNull(request.headers[RpcHeaders.REQUEST_ID])
                    seen.add(outboundTrace)
                    respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {}.use { client ->
                for ((index, legacyTraceId) in traceIds.withIndex()) {
                    val parent = RequestContext("parent-$index", legacyTraceId, procedure = method.name)
                    withRequestContext(parent) {
                        assertEquals(7, client.call(method, 1))
                    }
                }
            }
        }
        assertEquals(traceIds, seen)
    }
}
