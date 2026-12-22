package io.kotandem.rpc.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: SseCodecTest
 * Description: 验证 Server-Sent Events 文本编码、逐行解析、多行数据与大小限制。
 */
class SseCodecTest {
    @Test
    fun encodesAndParsesServerSentEventFields() {
        val text = SseCodec.encode(
            SseEvent(id = "7", event = "delivery", data = "line1\nline2", retryMillis = 250),
        )
        assertEquals("id: 7\nevent: delivery\nretry: 250\ndata: line1\ndata: line2\n\n", text)
        val events = parse(text)
        assertEquals(1, events.size)
        assertEquals(SseEvent("7", "delivery", "line1\nline2", 250), events.single())
    }

    @Test
    fun ignoresCommentsAndDispatchesOnlyOnBlankLine() {
        val parser = SseCodec.parser()
        assertNull(parser.feed(": keep-alive"))
        assertNull(parser.feed("event: heartbeat"))
        assertNull(parser.feed("data: {}"))
        assertEquals(SseEvent(event = "heartbeat", data = "{}"), parser.feed(""))
        assertNull(parser.feed(""))
        assertNull(parser.feed("data:partial"))
        assertNull(parser.feed("data: tail"))
        assertEquals("partial\ntail", parser.feed("")?.data)
    }

    @Test
    fun enforcesLineAndDataLimits() {
        val parser = SseCodec.parser()
        assertFailsWith<IllegalArgumentException> { parser.feed("data: " + "a".repeat(SseCodec.MAX_LINE_LENGTH)) }
        val second = SseCodec.parser()
        assertFailsWith<IllegalArgumentException> {
            repeat(10) { second.feed("data: " + "a".repeat(7_000)) }
        }
        assertFailsWith<IllegalArgumentException> {
            SseCodec.encode(SseEvent(data = "a".repeat(SseCodec.MAX_DATA_LENGTH + 1)))
        }
    }

    @Test
    fun retryOnlyEventDoesNotRequireData() {
        val parser = SseCodec.parser()
        assertNull(parser.feed("retry: 100"))
        assertEquals(SseEvent(retryMillis = 100), parser.feed(""))
        val encoded = SseCodec.encode(SseEvent(retryMillis = 100))
        assertEquals("retry: 100\n\n", encoded)
    }

    private fun parse(text: String): List<SseEvent> {
        val parser = SseCodec.parser()
        val events = mutableListOf<SseEvent>()
        for (line in text.split('\n')) parser.feed(line)?.let { events += it }
        return events
    }
}
