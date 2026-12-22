package io.kotandem.server.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.core.context.Principal
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Change
import io.kotandem.sync.subscription.Subscribe
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

/**
 * Project Name: KoTandem
 * Class Name: ProtocolReplayTest
 * Description: 用旧客户端的原始 HTTP 与 WebSocket 帧验证幂等写拒绝策略及读取、订阅兼容性。
 */
class ProtocolReplayTest {
    @Test
    fun keylessWritesAreRejectedWhileLegacyReadsAndSubscriptionsContinueToWork() = runBlocking {
        val writes = AtomicInteger(0)
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            idempotency = testIdempotencyStore(),
            configure = {
                val read = procedure<Int, Int>("v1.test.read", RpcMethodPolicy(readOnly = true))
                val write = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
                val updates = procedure<Int, Int>("v1.test.updates")
                bind(read) { _, value -> value + 1 }
                bind(write) { _, value ->
                    writes.incrementAndGet()
                    value * 2
                }
                bindStream(updates) { _, input, after ->
                    val next = (after ?: 0L) + 1
                    if (next <= 2) Change(next, input + next.toInt(), snapshot = after == null) else null
                }
            },
        ) { port ->
            // 旧帧读取：纯 JSON 请求体、旧认证头和读取策略保持原样。
            val read = postRpc(port, "v1.test.read", "7")
            assertEquals(200, read.statusCode())
            assertEquals("8", read.body())

            // 旧客户端对已声明幂等的写过程不带 Idempotency-Key：稳定拒绝，不做无幂等降级。
            val rejected = postRpc(port, "v1.test.write", "5")
            assertEquals(400, rejected.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(rejected.body()).code)
            assertEquals(0, writes.get())

            // 新调用方带键成功；同一身份、过程、键号重放历史响应而不再次执行写入。
            val first = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals(200, first.statusCode())
            assertEquals("10", first.body())
            assertEquals(1, writes.get())
            val replay = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals(200, replay.statusCode())
            assertEquals("10", replay.body())
            assertEquals("true", replay.headers().firstValue("Idempotent-Replayed").orElse(null))
            assertEquals(1, writes.get())

            // 旧单订阅帧（无 id、无 procedure）继续可用，响应也保持旧形状。
            val socket = connectWebSocket(port, "/sync/v1.test.updates")
            try {
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(1))))
                val firstUpdate = socket.await { it.string("revision") == "1" }
                assertNull(firstUpdate.string("id"))
                assertEquals("2", firstUpdate.string("value"))
                socket.send(requestJson.encodeToString(Ack(1)))
                val secondUpdate = socket.await { it.string("revision") == "2" }
                assertNull(secondUpdate.string("id"))
                assertEquals("3", secondUpdate.string("value"))
            } finally {
                socket.abort()
            }
        }
    }
}
