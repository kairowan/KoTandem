package io.kotandem.server.transport

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.core.context.Principal
import io.kotandem.core.context.currentRequestContext
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.rpc.protocol.RpcHeaders
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
private const val PARENT_ID = "00f067aa0ba902b7"
private const val TRACEPARENT = "00-$TRACE_ID-$PARENT_ID-01"

/**
 * Project Name: KoTandem
 * Class Name: TraceparentServerTest
 * Description: 用真实回环 RPC 请求验证入站 traceparent 的校验、冲突策略、上下文传播与完成追踪回调。
 */
class TraceparentServerTest {
    @Test
    fun validTraceparentSetsContextAndCompletionTrace() = runBlocking {
        val observedTraceId = AtomicReference<String?>(null)
        val completions = CopyOnWriteArrayList<RpcCompleted>()
        val traces = CopyOnWriteArrayList<RpcTrace>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            events = EventSink { event -> if (event is RpcCompleted) completions += event },
            onTrace = { traces += it },
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value ->
                    observedTraceId.set(currentRequestContext().traceId)
                    value
                }
            },
        ) { port ->
            val response = postRpc(
                port,
                "v1.test.echo",
                "\"hello\"",
                headers = mapOf(RpcHeaders.TRACEPARENT to TRACEPARENT),
            )
            assertEquals(200, response.statusCode())
            assertEquals("\"hello\"", response.body())
            assertEquals(TRACE_ID, response.headers().firstValue(RpcHeaders.TRACE_ID).orElse(null))
            assertEquals(TRACE_ID, observedTraceId.get())

            val completion = completions.single()
            assertEquals(200, completion.status)
            assertEquals(TRACE_ID, completion.traceId)
            assertEquals("v1.test.echo", completion.procedure)
            val trace = traces.single()
            assertEquals(TRACE_ID, trace.traceId)
            assertEquals(PARENT_ID, trace.parentSpanId)
            assertTrue(trace.sampled)
            assertTrue(trace.spanId.matches(Regex("[0-9a-f]{16}")), "unexpected span id ${trace.spanId}")
            assertTrue(trace.spanId.any { it != '0' })
            assertEquals(completion.requestId, trace.requestId)
            assertEquals(completion.durationMillis, trace.durationMillis)
            assertEquals(200, trace.status)
        }
    }

    @Test
    fun conflictingOrInvalidTraceparentRejectsWithInvalidRequest() = runBlocking {
        val handled = AtomicInteger(0)
        val completions = CopyOnWriteArrayList<RpcCompleted>()
        val traces = CopyOnWriteArrayList<RpcTrace>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            events = EventSink { event -> if (event is RpcCompleted) completions += event },
            onTrace = { traces += it },
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value ->
                    handled.incrementAndGet()
                    value
                }
            },
        ) { port ->
            val matching = postRpc(
                port,
                "v1.test.echo",
                "\"ok\"",
                headers = mapOf(RpcHeaders.TRACEPARENT to TRACEPARENT, RpcHeaders.TRACE_ID to TRACE_ID),
            )
            assertEquals(200, matching.statusCode())
            assertEquals(TRACE_ID, matching.headers().firstValue(RpcHeaders.TRACE_ID).orElse(null))
            assertEquals(1, handled.get())

            val conflict = postRpc(
                port,
                "v1.test.echo",
                "\"ok\"",
                headers = mapOf(RpcHeaders.TRACEPARENT to TRACEPARENT, RpcHeaders.TRACE_ID to "other-trace"),
            )
            assertEquals(400, conflict.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(conflict.body()).code)
            assertEquals(1, handled.get())

            val invalid = postRpc(
                port,
                "v1.test.echo",
                "\"ok\"",
                headers = mapOf(RpcHeaders.TRACEPARENT to "00-not-a-valid-traceparent"),
            )
            assertEquals(400, invalid.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(invalid.body()).code)
            assertEquals(1, handled.get())

            assertEquals(listOf(200, 400, 400), completions.map { it.status })
            assertEquals(3, traces.size)
            assertNotNull(traces[0].parentSpanId)
            assertNull(traces[1].parentSpanId)
            assertNull(traces[2].parentSpanId)
            assertTrue(traces.all { it.traceId.length == 32 })
        }
    }

    @Test
    fun generatedAndLegacyTraceIdsStillCompleteWithLocalSpan() = runBlocking {
        val observedTraceId = AtomicReference<String?>(null)
        val traces = CopyOnWriteArrayList<RpcTrace>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            onTrace = { traces += it },
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value ->
                    observedTraceId.set(currentRequestContext().traceId)
                    value
                }
            },
        ) { port ->
            val generated = postRpc(port, "v1.test.echo", "\"a\"")
            assertEquals(200, generated.statusCode())
            val generatedTrace = generated.headers().firstValue(RpcHeaders.TRACE_ID).orElse(null)
            assertNotNull(generatedTrace)
            assertTrue(generatedTrace.matches(Regex("[0-9a-f]{32}")))
            assertEquals(generatedTrace, observedTraceId.get())

            val legacy = postRpc(port, "v1.test.echo", "\"b\"", headers = mapOf(RpcHeaders.TRACE_ID to "legacy-trace"))
            assertEquals(200, legacy.statusCode())
            assertEquals("legacy-trace", legacy.headers().firstValue(RpcHeaders.TRACE_ID).orElse(null))
            assertEquals("legacy-trace", observedTraceId.get())

            assertEquals(2, traces.size)
            assertEquals(generatedTrace, traces[0].traceId)
            assertNull(traces[0].parentSpanId)
            assertTrue(traces[0].sampled)
            assertEquals("legacy-trace", traces[1].traceId)
            assertNull(traces[1].parentSpanId)
        }
    }
}
