package io.kotandem.contract.response

import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.FieldViolation
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ResponseCodecTest
 * Description: 验证原始、标准与自定义响应的编解码边界和数值错误码映射。
 */
class ResponseCodecTest {
    private val context = ResponseContext("req-1", 1_780_000_000_000, "demo.query")

    @Test
    fun rawCodecPreservesTheExistingWireValues() {
        val value = JsonPrimitive("pong")
        val success = RawResponseCodec.encodeSuccess(value, context)
        assertEquals("\"pong\"", success)
        assertEquals(value, RawResponseCodec.decodeSuccess(success))
        val failure = ErrorBody(RpcError.INVALID_REQUEST.code, listOf(FieldViolation("name", "not_blank")))
        val encoded = RawResponseCodec.encodeFailure(failure, context)
        assertEquals(failure, RawResponseCodec.decodeFailure(encoded, 400))
        assertNull(RawResponseCodec.decodeFailure("not json", 400))
    }

    @Test
    fun standardCodecWrapsAndUnwrapsSuccessWithoutLeakingContextIntoData() {
        val value = Json.parseToJsonElement("""{"id":"10001"}""")
        val encoded = StandardResponseCodec.encodeSuccess(value, context)
        val envelope = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(0, envelope.getValue("code").jsonPrimitive.int)
        assertEquals("success", envelope.getValue("message").jsonPrimitive.content)
        assertEquals("req-1", envelope.getValue("requestId").jsonPrimitive.content)
        assertEquals(1_780_000_000_000, envelope.getValue("timestamp").jsonPrimitive.content.toLong())
        assertEquals(value, envelope.getValue("data"))
        assertEquals(value, StandardResponseCodec.decodeSuccess(encoded))
    }

    @Test
    fun standardCodecMapsPublicErrorsAndPreservesFields() {
        val error = ErrorBody(RpcError.INVALID_REQUEST.code, listOf(FieldViolation("name", "not_blank")))
        val encoded = StandardResponseCodec.encodeFailure(error, context)
        val envelope = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(40001, envelope.getValue("code").jsonPrimitive.int)
        assertEquals("invalid_request", envelope.getValue("message").jsonPrimitive.content)
        assertTrue(envelope.containsKey("data"))
        assertEquals(error, StandardResponseCodec.decodeFailure(encoded, 400))
        assertNull(StandardResponseCodec.decodeFailure(encoded, 500))
        assertEquals(RpcError.INVALID_REQUEST, RpcError.entries.single { StandardResponseCodes.forError(it) == 40001 })
        assertEquals(40001, StandardResponseCodes.forError(RpcError.INVALID_REQUEST))
        assertNull(StandardResponseCodes.errorFor(1))
        assertFailsWith<RpcFailure> {
            StandardResponseCodec.decodeSuccess(encoded)
        }.let { assertEquals(RpcError.INVALID_REQUEST, it.error) }
        assertFailsWith<SerializationException> { StandardResponseCodec.decodeSuccess("{}") }
    }

    @Test
    fun standardCodecPreservesCustomBusinessErrorCodes() {
        val error = ErrorBody("order_not_found", listOf(FieldViolation("id", "missing")))
        val encoded = StandardResponseCodec.encodeFailure(error, context)
        val envelope = Json.parseToJsonElement(encoded).jsonObject
        assertEquals("order_not_found", envelope.getValue("message").jsonPrimitive.content)
        assertEquals(error, StandardResponseCodec.decodeFailure(encoded, 400))
    }
}
