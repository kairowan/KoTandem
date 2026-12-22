package io.kotandem.rpc.protocol

import io.kotandem.core.context.RequestContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: TraceparentTest
 * Description: 覆盖 W3C traceparent 的合法解析、格式化、生成与非法输入拒绝。
 */
class TraceparentTest {
    @Test
    fun parsesAndFormatsVersion00Headers() {
        val header = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        val parsed = assertNotNull(Traceparent.parse(header))
        assertEquals("00", parsed.version)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", parsed.traceId)
        assertEquals("00f067aa0ba902b7", parsed.parentId)
        assertTrue(parsed.sampled)
        assertEquals(emptyList(), parsed.extraFields)
        assertEquals(header, parsed.format())

        val unsampled = assertNotNull(
            Traceparent.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00"),
        )
        assertFalse(unsampled.sampled)
        assertEquals(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00",
            unsampled.format(),
        )
    }

    @Test
    fun rejectsMalformedTraceparentHeaders() {
        val invalid = listOf(
            "",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0g",
            "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "0-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            " 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
        )
        for (value in invalid) assertNull(Traceparent.parse(value), "Unexpected parse: $value")
    }

    @Test
    fun preservesExtraFieldsForFutureVersions() {
        val header = "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra"
        val parsed = assertNotNull(Traceparent.parse(header))
        assertEquals("01", parsed.version)
        assertEquals(listOf("extra"), parsed.extraFields)
        assertEquals(header, parsed.format())
        assertNull(Traceparent.parse("$header-"))
        assertNull(Traceparent.parse("$header-UPPER"))
    }

    @Test
    fun constructorRejectsInvalidIdentifiersAndVersions() {
        assertFailsWith<IllegalArgumentException> {
            Traceparent(traceId = "0".repeat(32), parentId = "1".repeat(16))
        }
        assertFailsWith<IllegalArgumentException> {
            Traceparent(traceId = "a".repeat(32), parentId = "0".repeat(16))
        }
        assertFailsWith<IllegalArgumentException> {
            Traceparent(traceId = "a".repeat(32), parentId = "1".repeat(16), version = "ff")
        }
        assertFailsWith<IllegalArgumentException> {
            Traceparent(
                traceId = "a".repeat(32),
                parentId = "1".repeat(16),
                extraFields = listOf("extra"),
            )
        }
    }

    @Test
    fun generatesHeadersThatRoundTrip() {
        val generated = Traceparent.generate(Random(7))
        assertEquals("00", generated.version)
        assertEquals(32, generated.traceId.length)
        assertEquals(16, generated.parentId.length)
        assertTrue(generated.sampled)
        assertEquals(generated, Traceparent.parse(generated.format()))

        val fixedTraceId = "4bf92f3577b34da6a3ce929d0e0e4736"
        val linked = assertNotNull(Traceparent.fromTraceId(fixedTraceId, Random(9)))
        assertEquals(fixedTraceId, linked.traceId)
        assertTrue(linked.parentId.length == 16 && linked.parentId.any { it != '0' })
        assertEquals(linked, Traceparent.parse(linked.format()))
        assertNull(Traceparent.fromTraceId("trace-1"))
        assertNull(Traceparent.fromTraceId("4BF92F3577B34DA6A3CE929D0E0E4736"))
        assertNull(Traceparent.fromTraceId("0".repeat(32)))

        val context = RequestContext(
            requestId = "request-1",
            traceId = fixedTraceId,
            procedure = "user.get",
        )
        val fromContext = assertNotNull(Traceparent.fromRequestContext(context, Random(11)))
        assertEquals(fixedTraceId, fromContext.traceId)
        assertEquals(fromContext, Traceparent.parse(fromContext.format()))

        val legacy = RequestContext("request-1", "trace-1", procedure = "user.get")
        assertNull(Traceparent.fromRequestContext(legacy))
    }
}
