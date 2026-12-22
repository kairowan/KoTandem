package io.kotandem.sync.subscription

import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Project Name: KoTandem
 * Class Name: SubscriptionProtocolTest
 * Description: 验证旧订阅帧的 JSON 不变，以及共享端点多路复用帧的字段和标识规则。
 */
class SubscriptionProtocolTest {
    @Test
    fun legacySubscribeEncodingDoesNotGainSharedFields() {
        val input = buildJsonObject { put("id", "1") }
        assertEquals(
            """{"token":"token","input":{"id":"1"},"after":4}""",
            requestJson.encodeToString(Subscribe("token", input, after = 4)),
        )
        assertEquals(
            """{"token":"token","input":{"id":"1"}}""",
            requestJson.encodeToString(Subscribe("token", input)),
        )
    }

    @Test
    fun legacyDeliveryAndAckEncodingDoesNotGainSubscriptionId() {
        val value = buildJsonObject { put("x", 1) }
        assertEquals(
            """{"revision":2,"value":{"x":1},"snapshot":true}""",
            responseJson.encodeToString(Delivery(2, value, snapshot = true)),
        )
        assertEquals("{}", responseJson.encodeToString(Delivery()))
        assertEquals("{}", responseJson.encodeToString(Ack()))
        assertEquals("""{"revision":3}""", responseJson.encodeToString(Ack(3)))
    }

    @Test
    fun sharedFramesCarryIdsAndProcedure() {
        val subscribe = requestJson.encodeToString(
            Subscribe(
                token = "token",
                input = JsonPrimitive(7),
                after = 5,
                id = "sub:1",
                procedure = "v1.test.updates",
            ),
        )
        assertEquals(
            """{"token":"token","input":7,"after":5,"id":"sub:1","procedure":"v1.test.updates"}""",
            subscribe,
        )
        val decoded = requestJson.decodeFromString<Subscribe>(subscribe)
        assertEquals("sub:1", decoded.id)
        assertEquals("v1.test.updates", decoded.procedure)
        assertEquals(5, decoded.after)

        assertEquals(
            """{"revision":6,"value":8,"id":"sub:1"}""",
            responseJson.encodeToString(Delivery(revision = 6, value = JsonPrimitive(8), id = "sub:1")),
        )
        assertEquals(
            """{"id":"sub:1"}""",
            responseJson.encodeToString(Delivery(id = "sub:1")),
        )
        assertEquals(
            """{"revision":6,"id":"sub:1"}""",
            responseJson.encodeToString(Ack(6, "sub:1")),
        )
        assertEquals("""{"id":"sub:1"}""", responseJson.encodeToString(Ack(id = "sub:1")))
    }

    @Test
    fun unsubscribeHasItsOwnWireField() {
        val encoded = requestJson.encodeToString(Unsubscribe("sub:1"))
        assertEquals("""{"unsubscribe":"sub:1"}""", encoded)
        assertEquals("sub:1", requestJson.decodeFromString<Unsubscribe>(encoded).id)
        // 心跳确认不带 revision 时也只编码 id，因此注销必须使用不同字段。
        assertTrue(requestJson.encodeToString(Ack(id = "sub:1")) != encoded)
    }

    @Test
    fun oldClientsTolerateNewFieldsOnDelivery() {
        val decoded = responseJson.decodeFromString<Delivery>(
            """{"revision":4,"value":9,"snapshot":true,"id":"sub:1"}""",
        )
        assertEquals(4, decoded.revision)
        assertEquals(JsonPrimitive(9), decoded.value)
        assertTrue(decoded.snapshot)
        assertEquals("sub:1", decoded.id)
    }

    @Test
    fun subscriptionIdsAreBoundedSafeCharacters() {
        assertTrue(SubscriptionIds.isValid("a"))
        assertTrue(SubscriptionIds.isValid("Sub_1.2:-x"))
        assertTrue(SubscriptionIds.isValid("a".repeat(64)))
        assertFalse(SubscriptionIds.isValid(""))
        assertFalse(SubscriptionIds.isValid("a".repeat(65)))
        assertFalse(SubscriptionIds.isValid("a/b"))
        assertFalse(SubscriptionIds.isValid("a b"))
        assertFalse(SubscriptionIds.isValid("a\nb"))
        assertFalse(SubscriptionIds.isValid("订阅"))
    }
}
