package io.kotandem.file.transfer

import io.kotandem.file.model.FileRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Project Name: KoTandem
 * Class Name: HttpRangesTest
 * Description: 验证单区间 Range 解析、结束位置截断、后缀、越界、多区间、错误原因和内容范围头生成。
 */
class HttpRangesTest {
    @Test
    fun parsesSatisfiableSingleRangesAndClampsTheEnd() {
        assertEquals(HttpRangeResolution.Full, HttpRanges.parse(null, 10))
        assertEquals(HttpRangeResolution.Full, HttpRanges.parse("   ", 10))
        assertEquals(200, HttpRangeResolution.Full.statusCode)

        val cases = listOf(
            Triple("bytes=0-0", FileRange(0, 0), "bytes 0-0/10"),
            Triple("bytes=2-5", FileRange(2, 5), "bytes 2-5/10"),
            Triple("bytes=5-100", FileRange(5, 9), "bytes 5-9/10"),
            Triple("bytes=3-", FileRange(3, 9), "bytes 3-9/10"),
            Triple("bytes=-3", FileRange(7, 9), "bytes 7-9/10"),
            Triple("bytes=-30", FileRange(0, 9), "bytes 0-9/10"),
            Triple("bytes=-10", FileRange(0, 9), "bytes 0-9/10"),
            Triple("BYTES=1-2", FileRange(1, 2), "bytes 1-2/10"),
            Triple(" bytes=4-7 ", FileRange(4, 7), "bytes 4-7/10"),
            Triple("bytes=0-9", FileRange(0, 9), "bytes 0-9/10"),
        )
        for ((header, expectedRange, expectedContentRange) in cases) {
            val result = assertIs<HttpRangeResolution.Partial>(HttpRanges.parse(header, 10), header)
            assertEquals(expectedRange, result.range, header)
            assertEquals(expectedContentRange, result.contentRange, header)
            assertEquals(expectedRange.length, result.contentLength, header)
            assertEquals(206, result.statusCode, header)
        }
        val singleByte = assertIs<HttpRangeResolution.Partial>(HttpRanges.parse("bytes=0-0", 10))
        assertEquals(1L, singleByte.contentLength)
    }

    @Test
    fun reportsUnsatisfiableMalformedAndMultipleRanges() {
        for (header in listOf("bytes=10-10", "bytes=10-", "bytes=20-30", "bytes=-0")) {
            val result = assertIs<HttpRangeResolution.Unsatisfiable>(HttpRanges.parse(header, 10), header)
            assertEquals("bytes */10", result.contentRange, header)
            assertEquals(416, result.statusCode, header)
        }
        val emptyFile = assertIs<HttpRangeResolution.Unsatisfiable>(HttpRanges.parse("bytes=0-0", 0))
        assertEquals("bytes */0", emptyFile.contentRange)
        assertIs<HttpRangeResolution.Unsatisfiable>(HttpRanges.parse("bytes=-1", 0))

        assertEquals(
            HttpRangeResolution.Rejected(HttpRangeError.MultipleRanges),
            HttpRanges.parse("bytes=0-1,4-5", 10),
        )
        assertEquals(
            HttpRangeResolution.Rejected(HttpRangeError.MultipleRanges),
            HttpRanges.parse("bytes=0-1,", 10),
        )
        assertEquals(
            HttpRangeResolution.Rejected(HttpRangeError.UnsupportedUnit),
            HttpRanges.parse("items=0-1", 10),
        )
        assertEquals(
            HttpRangeResolution.Rejected(HttpRangeError.UnsupportedUnit),
            HttpRanges.parse("chars=0-5", 10),
        )
        for (header in listOf(
            "bytes",
            "bytes=",
            "bytes=-",
            "bytes=abc-def",
            "bytes=0",
            "bytes=0-1-2",
            "bytes=1 - 2",
            "bytes=+1-2",
            "bytes=1-a",
            "bytes=5-4",
            "bytes=10-abc",
            "bytes=10-5",
            "bytes=--1",
            "bytes=0-1\r\nX: y",
            "\r\n",
            "bytes=1-999999999999999999999999",
        )) {
            assertEquals(
                HttpRangeResolution.Rejected(HttpRangeError.Malformed),
                HttpRanges.parse(header, 10),
                header,
            )
        }
        assertEquals(400, HttpRangeResolution.Rejected(HttpRangeError.Malformed).statusCode)
        assertFailsWith<IllegalArgumentException> { HttpRanges.parse("bytes=0-1", -1) }
    }

    @Test
    fun formatsRequestAndContentRangeValues() {
        assertEquals("bytes=10-19", HttpRanges.request(FileRange(10, 19)))
        assertEquals("bytes=-5", HttpRanges.suffixRequest(5))
        assertFailsWith<IllegalArgumentException> { HttpRanges.suffixRequest(0) }
        assertFailsWith<IllegalArgumentException> { HttpRanges.suffixRequest(-1) }
        assertEquals("bytes 10-19/20", HttpRanges.contentRange(FileRange(10, 19), 20))
        assertFailsWith<IllegalArgumentException> { HttpRanges.contentRange(FileRange(10, 20), 20) }
        assertFailsWith<IllegalArgumentException> { HttpRanges.contentRange(FileRange(0, 0), 0) }
        assertEquals("bytes */20", HttpRanges.unsatisfiableContentRange(20))
        assertEquals("bytes */0", HttpRanges.unsatisfiableContentRange(0))
        assertFailsWith<IllegalArgumentException> { HttpRanges.unsatisfiableContentRange(-1) }
        val range = FileRange(10, 19)
        assertEquals(
            HttpRangeResolution.Partial(range, "bytes 10-19/20"),
            HttpRanges.parse(HttpRanges.request(range), 20),
        )
    }
}
