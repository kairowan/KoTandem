package io.kotandem.rpc.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Project Name: KoTandem
 * Class Name: CborJsonTest
 * Description: 验证纯 Kotlin CBOR 编解码对 JSON 数据模型的往返、已知字节向量与边界拒绝。
 */
class CborJsonTest {
    @Test
    fun roundTripsJsonDataModelAndKnownVectors() {
        val element = buildJsonObject {
            put("text", "héllo\n")
            put("int", 42)
            put("negative", -17)
            put("long", Long.MAX_VALUE)
            put("double", 1.5)
            put("bool", true)
            put("nothing", JsonNull)
            put("array", buildJsonArray {
                add(JsonPrimitive(0))
                add(JsonPrimitive("x"))
                add(JsonNull)
            })
            put("nested", buildJsonObject { put("k", "v") })
        }
        assertEquals(element, CborJson.decode(CborJson.encode(element)))

        assertEquals("a1616101", hex(CborJson.encode(buildJsonObject { put("a", 1) })))
        assertEquals(
            buildJsonObject { put("a", 1) },
            CborJson.decode(byteArrayOf(0xa1.toByte(), 0x61, 0x61, 0x01)),
        )
        assertEquals(JsonPrimitive(-1_000L), CborJson.decode(CborJson.encode(JsonPrimitive(-1_000L))))
        assertEquals(JsonPrimitive(Long.MIN_VALUE + 1), CborJson.decode(CborJson.encode(JsonPrimitive(Long.MIN_VALUE + 1))))
    }

    @Test
    fun decodesIndefiniteContainersAndHalfPrecisionFloats() {
        val array = CborJson.decode(byteArrayOf(0x9f.toByte(), 0x01, 0x02, 0xff.toByte()))
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), array)
        val map = CborJson.decode(
            byteArrayOf(0xbf.toByte(), 0x61, 0x61, 0x01, 0xff.toByte()),
        )
        assertEquals(buildJsonObject { put("a", 1) }, map)
        val half = CborJson.decode(byteArrayOf(0xf9.toByte(), 0x3c, 0x00)) as JsonPrimitive
        assertEquals(1.0, half.double)
    }

    @Test
    fun rejectsMalformedUnsupportedAndOverLimitInput() {
        val invalid = listOf(
            byteArrayOf(0x82.toByte(), 0x01),
            byteArrayOf(0x41, 0x00),
            byteArrayOf(0xf9.toByte(), 0x7e, 0x00),
            byteArrayOf(0xa2.toByte(), 0x61, 0x61, 0x01, 0x61, 0x61, 0x02),
            byteArrayOf(0xa1.toByte(), 0x01, 0x02),
            byteArrayOf(0xc1.toByte(), 0x00),
        )
        for (bytes in invalid) assertFailsWith<IllegalArgumentException> { CborJson.decode(bytes) }
        assertFailsWith<IllegalArgumentException> {
            CborJson.decode(byteArrayOf(0xa1.toByte(), 0x61, 0x61, 0x01, 0x00))
        }
        assertFailsWith<IllegalArgumentException> { CborJson.encode(JsonPrimitive(Double.NaN)) }
        assertFailsWith<IllegalArgumentException> { CborJson.encode(JsonPrimitive(Double.POSITIVE_INFINITY)) }

        val nested = byteArrayOf(0x81.toByte(), 0x81.toByte(), 0x01)
        assertFailsWith<IllegalArgumentException> { CborJson.decode(nested, maxDepth = 1) }
        assertEquals(JsonArray(listOf(JsonArray(listOf(JsonPrimitive(1))))), CborJson.decode(nested, maxDepth = 2))
        assertFailsWith<IllegalArgumentException> {
            CborJson.decode(byteArrayOf(0x83.toByte(), 0x01, 0x02, 0x03), maxItems = 2)
        }

        var deep: JsonElement = JsonPrimitive(1)
        repeat(CborJson.MAX_DEPTH + 2) { deep = JsonArray(listOf(deep)) }
        assertFailsWith<IllegalArgumentException> { CborJson.encode(deep) }
        assertTrue(CborJson.encode(JsonArray(listOf(JsonPrimitive(1)))).isNotEmpty())
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }
}
