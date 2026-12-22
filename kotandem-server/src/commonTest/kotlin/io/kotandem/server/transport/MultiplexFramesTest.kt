package io.kotandem.server.transport

import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.sync.subscription.Subscribe
import io.kotandem.sync.subscription.Unsubscribe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Project Name: KoTandem
 * Class Name: MultiplexFramesTest
 * Description: 验证共享端点帧分类、标识与 procedure 校验，以及旧端点的帧被拒绝。
 */
class MultiplexFramesTest {
    @Test
    fun decodesSharedSubscribeAckAndUnsubscribe() {
        val subscribe = requestJson.encodeToString(
            Subscribe("token", buildJsonObject { put("v", 1) }, 4, "sub-1", "v1.test.updates"),
        )
        val decodedSubscribe = assertIs<MultiplexSubscribe>(decodeMultiplexInbound(subscribe))
        assertEquals("sub-1", decodedSubscribe.id)
        assertEquals("v1.test.updates", decodedSubscribe.procedure)
        assertEquals("token", decodedSubscribe.frame.token)
        assertEquals(4, decodedSubscribe.frame.after)

        val decodedAck = assertIs<MultiplexAck>(decodeMultiplexInbound("""{"id":"sub-1","revision":7}"""))
        assertEquals("sub-1", decodedAck.id)
        assertEquals(7, decodedAck.frame.revision)

        val heartbeatAck = assertIs<MultiplexAck>(decodeMultiplexInbound("""{"id":"sub-1"}"""))
        assertNull(heartbeatAck.frame.revision)
        assertEquals("sub-1", heartbeatAck.frame.id)

        val unsubscribe = assertIs<MultiplexUnsubscribe>(
            decodeMultiplexInbound(requestJson.encodeToString(Unsubscribe("sub-1"))),
        )
        assertEquals("sub-1", unsubscribe.id)
    }

    @Test
    fun rejectsLegacyFramesAndAmbiguousFields() {
        // 旧端点首帧/确认没有 id，共享端点无法按订阅归属，必须作为非法帧拒绝。
        for (text in listOf(
            """{"token":"token","input":1}""",
            """{"revision":1}""",
            """{"id":"a","revision":1,"unsubscribe":"b"}""",
            """{"unsubscribe":"a","revision":1}""",
            """{"token":"token","input":1,"id":"a"}""",
            """{"token":"token","input":1,"procedure":"v1.test.a"}""",
            """not-json""",
            """[]""",
            """{"id":"a","extra":true}""",
        )) {
            val failure = assertFailsWith<RpcFailure> { decodeMultiplexInbound(text) }
            assertEquals(RpcError.INVALID_REQUEST, failure.error)
        }
    }

    @Test
    fun validatesSubscriptionIdAndProcedure() {
        val valid = """{"token":"t","input":1,"id":"Sub_1.2:-x","procedure":"v1.test.updates"}"""
        assertEquals("Sub_1.2:-x", assertIs<MultiplexSubscribe>(decodeMultiplexInbound(valid)).id)

        for (id in listOf("", "a".repeat(65), "a/b", "a b")) {
            val text = """{"token":"t","input":1,"id":"$id","procedure":"v1.test.updates"}"""
            val failure = assertFailsWith<RpcFailure> { decodeMultiplexInbound(text) }
            assertEquals(RpcError.INVALID_REQUEST, failure.error)
        }
        for (procedure in listOf("", "bad\nname", "a".repeat(129))) {
            val escaped = procedure.replace("\n", "\\n")
            val text = """{"token":"t","input":1,"id":"a","procedure":"$escaped"}"""
            val failure = assertFailsWith<RpcFailure> { decodeMultiplexInbound(text) }
            assertEquals(RpcError.INVALID_REQUEST, failure.error)
        }
    }

    @Test
    fun sharedSubscribeAllowsArbitraryJsonInput() {
        val text = requestJson.encodeToString(
            Subscribe("t", JsonPrimitive(3), null, "a", "v1.test.updates"),
        )
        assertEquals(JsonPrimitive(3), assertIs<MultiplexSubscribe>(decodeMultiplexInbound(text)).frame.input)
    }
}
