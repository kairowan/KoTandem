package io.kotandem.monitoring.tracing

import io.kotandem.core.context.RequestContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SpanContextTest
 * Description: 验证 W3C span 标识的生成、traceparent 父子关系、RequestContext 接入与非法输入拒绝。
 */
class SpanContextTest {
    private val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
    private val header = "00-$traceId-00f067aa0ba902b7-01"

    @Test
    fun fromTraceparentCreatesChildSpanAndPropagatesIt() {
        val child = assertNotNull(SpanContext.fromTraceparent(header, Random(7)))
        val parsed = assertNotNull(Traceparent.parse(header))
        assertEquals(parsed.traceId, child.traceId)
        assertEquals(parsed.parentId, child.parentSpanId)
        assertNotEquals(parsed.parentId, child.spanId)
        assertTrue(Traceparent.isValidSpanId(child.spanId))
        assertTrue(child.sampled)

        val outbound = assertNotNull(Traceparent.parse(child.toTraceparent()))
        assertEquals(child.traceId, outbound.traceId)
        assertEquals(child.spanId, outbound.parentId)
        assertEquals(parsed.parentId, child.parentSpanId)
        assertTrue(outbound.sampled)

        val unsampled = assertNotNull(
            SpanContext.fromTraceparent("00-$traceId-00f067aa0ba902b7-00", Random(8)),
        )
        assertFalse(unsampled.sampled)
        val unsampledHeader = assertNotNull(Traceparent.parse(unsampled.toTraceparent()))
        assertFalse(unsampledHeader.sampled)
    }

    @Test
    fun rejectsMalformedTraceparentAndIdentifiers() {
        assertNull(SpanContext.fromTraceparent("not-a-traceparent"))
        assertNull(SpanContext.fromTraceparent("00-$traceId-" + "0".repeat(16) + "-01"))
        assertFailsWith<IllegalArgumentException> {
            SpanContext(traceId = "trace-1", spanId = "00f067aa0ba902b7")
        }
        assertFailsWith<IllegalArgumentException> {
            SpanContext(traceId = traceId, spanId = "0".repeat(16))
        }
        assertFailsWith<IllegalArgumentException> {
            SpanContext(traceId = traceId, spanId = "00f067aa0ba902b7", parentSpanId = "short")
        }
    }

    @Test
    fun fromRequestContextNeedsW3cTraceIdAndKeepsOptionalParent() {
        val context = RequestContext(requestId = "request-1", traceId = traceId, procedure = "user.get")
        val span = assertNotNull(SpanContext.fromRequestContext(context, Random(3)))
        assertEquals(traceId, span.traceId)
        assertNull(span.parentSpanId)
        assertTrue(Traceparent.isValidSpanId(span.spanId))
        assertTrue(span.sampled)

        val withParent = assertNotNull(SpanContext.fromRequestContext(context, header, Random(4)))
        assertEquals(traceId, withParent.traceId)
        assertEquals("00f067aa0ba902b7", withParent.parentSpanId)
        assertTrue(withParent.sampled)

        val mismatched = assertNotNull(
            SpanContext.fromRequestContext(
                context,
                "00-11111111111111111111111111111111-00f067aa0ba902b7-01",
                Random(5),
            ),
        )
        assertEquals(traceId, mismatched.traceId)
        assertNull(mismatched.parentSpanId)

        val invalidHeader = assertNotNull(SpanContext.fromRequestContext(context, "invalid", Random(6)))
        assertEquals(traceId, invalidHeader.traceId)
        assertNull(invalidHeader.parentSpanId)

        val legacy = RequestContext(requestId = "request-2", traceId = "trace-1", procedure = "user.get")
        assertNull(SpanContext.fromRequestContext(legacy, Random(7)))
        assertNull(SpanContext.fromRequestContext(legacy, header, Random(8)))
    }

    @Test
    fun newSpanIdIsValidLowercaseHex() {
        val ids = List(4) { Traceparent.newSpanId(Random(it)) }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all(Traceparent::isValidSpanId))
        assertTrue(ids.all { it.length == 16 && it == it.lowercase() })
        assertTrue(Traceparent.isValidTraceId(traceId))
        assertFalse(Traceparent.isValidTraceId("trace-1"))
        assertFalse(Traceparent.isValidSpanId("0".repeat(16)))
    }
}
