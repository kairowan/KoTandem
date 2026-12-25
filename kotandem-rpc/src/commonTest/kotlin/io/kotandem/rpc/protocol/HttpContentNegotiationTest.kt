package io.kotandem.rpc.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: HttpContentNegotiationTest
 * Description: 验证 Accept/Accept-Encoding/Content-Encoding 协商和 gzip 编解码边界。
 */
class HttpContentNegotiationTest {
    @Test
    fun negotiatesGzipWithQualityAndWildcardRules() {
        assertFalse(HttpContentNegotiation.acceptsGzip(null))
        assertTrue(HttpContentNegotiation.acceptsGzip(listOf("gzip")))
        assertTrue(HttpContentNegotiation.acceptsGzip(listOf("br, gzip;q=0.5")))
        assertTrue(HttpContentNegotiation.acceptsGzip(listOf("*")))
        assertFalse(HttpContentNegotiation.acceptsGzip(listOf("gzip;q=0")))
        assertFalse(HttpContentNegotiation.acceptsGzip(listOf("gzip;q=0, *;q=1")))
        assertFalse(HttpContentNegotiation.acceptsGzip(listOf("*;q=0")))
        assertFalse(HttpContentNegotiation.acceptsGzip(listOf("gzip;q=invalid")))
        assertTrue(HttpContentNegotiation.acceptsGzip(listOf("br", "gzip")))
    }

    @Test
    fun parsesOnlyKnownContentEncodings() {
        assertEquals(HttpContentCoding.IDENTITY, HttpContentNegotiation.parseContentEncoding(null))
        assertEquals(HttpContentCoding.IDENTITY, HttpContentNegotiation.parseContentEncoding(" identity "))
        assertEquals(HttpContentCoding.GZIP, HttpContentNegotiation.parseContentEncoding("GZip"))
        assertNull(HttpContentNegotiation.parseContentEncoding("br"))
        assertNull(HttpContentNegotiation.parseContentEncoding("gzip, gzip"))
    }

    @Test
    fun selectsCborOnlyWhenPreferredOverJson() {
        assertEquals(HttpContentFormat.JSON, HttpContentNegotiation.selectResponseFormat(null))
        assertEquals(HttpContentFormat.JSON, HttpContentNegotiation.selectResponseFormat(listOf("*/*")))
        assertEquals(HttpContentFormat.CBOR, HttpContentNegotiation.selectResponseFormat(listOf("application/cbor")))
        assertEquals(
            HttpContentFormat.JSON,
            HttpContentNegotiation.selectResponseFormat(listOf("application/json, application/cbor")),
        )
        assertEquals(
            HttpContentFormat.CBOR,
            HttpContentNegotiation.selectResponseFormat(listOf("application/json;q=0.5, application/cbor;q=0.9")),
        )
        assertEquals(
            HttpContentFormat.JSON,
            HttpContentNegotiation.selectResponseFormat(listOf("application/cbor;q=0")),
        )
    }

    @Test
    fun gzipRoundTripRespectsDecodedSizeLimitWhenSupported() {
        if (!gzipAvailable) return
        val encoded = gzipEncode("KoTandem".encodeToByteArray()) ?: error("Expected gzip bytes")
        assertEquals("KoTandem", gzipDecode(encoded, 8).decodeToString())
        assertFailsWith<GzipLimitExceeded> { gzipDecode(encoded, 7) }
        assertFailsWith<IllegalArgumentException> { gzipDecode(byteArrayOf(1, 2, 3), 64) }
        assertFailsWith<IllegalArgumentException> { gzipDecode(ByteArray(0), 64) }
        assertFailsWith<IllegalArgumentException> { gzipDecode(encoded.copyOf(encoded.size - 2), 64) }

        val emptyEncoded = gzipEncode(ByteArray(0)) ?: error("Expected empty gzip bytes")
        assertEquals(0, gzipDecode(emptyEncoded, 0).size)

        val largeText = "KoTandem-Native-Gzip-Payload-".repeat(1_000)
        val largeEncoded = gzipEncode(largeText.encodeToByteArray()) ?: error("Expected large gzip bytes")
        assertTrue(largeEncoded.size < largeText.length)
        assertEquals(largeText, gzipDecode(largeEncoded, largeText.length).decodeToString())
        assertFailsWith<GzipLimitExceeded> { gzipDecode(largeEncoded, largeText.length - 1) }
    }
}
