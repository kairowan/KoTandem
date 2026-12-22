package io.kotandem.server.transport

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.core.context.Principal
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Change
import io.kotandem.sync.subscription.Subscribe
import io.kotandem.sync.subscription.Unsubscribe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

private fun subscribe(
    id: String,
    input: Int,
    procedure: String = "v1.test.echo",
    token: String = "good",
): String = requestJson.encodeToString(Subscribe(token, JsonPrimitive(input), null, id, procedure))

/**
 * Project Name: KoTandem
 * Class Name: MultiplexServerTest
 * Description: 用真实回环端口验证共享 WebSocket 的独立确认、错误隔离、注销与每用户订阅额度。
 */
class MultiplexServerTest {
    @Test
    fun sharedConnectionIsolatesSubscriptionsAndProtocolErrors() = runBlocking {
        val ready = CompletableDeferred<Int>()
        val server = launch(Dispatchers.Default) {
            kotandem(
                port = 0,
                authenticate = { token -> if (token == "good") Principal("user") else null },
                onReady = { ready.complete(it) },
                limits = ServerLimits(maxSubscriptions = 8, maxSubscriptionsPerUser = 8),
            ) {
                bindStream(procedure<Int, Int>("v1.test.echo")) { _, input, after ->
                    val next = (after ?: 0L) + 1
                    if (next <= 10) Change(next, input * 10 + next.toInt(), snapshot = after == null) else null
                }
            }
        }
        var client: JdkWebSocketClient? = null
        try {
            val port = withTimeout(10_000) { ready.await() }
            val socket = connectWebSocket(port)
            client = socket
            socket.send(subscribe("a", 1))
            socket.send(subscribe("b", 2))

            val firstA = socket.await { it.string("id") == "a" && it.string("revision") == "1" }
            assertEquals("11", firstA.string("value"))
            assertEquals("true", firstA.string("snapshot"))
            val firstB = socket.await { it.string("id") == "b" && it.string("revision") == "1" }
            assertEquals("21", firstB.string("value"))

            // 只确认 a；b 尚未确认也不妨碍 a 收到下一版本。
            socket.send(requestJson.encodeToString(Ack(1, "a")))
            val secondA = socket.await { it.string("id") == "a" && it.string("revision") == "2" }
            assertEquals("12", secondA.string("value"))

            socket.send(requestJson.encodeToString(Ack(1, "b")))
            socket.await { it.string("id") == "b" && it.string("revision") == "2" }
            socket.send(requestJson.encodeToString(Ack(2, "b")))
            socket.await { it.string("id") == "b" && it.string("revision") == "3" }

            socket.send(requestJson.encodeToString(Unsubscribe("a")))
            socket.send(subscribe("c", 3, procedure = "v1.test.missing"))
            val missing = socket.await { it.string("id") == "c" }
            assertEquals("not_found", missing.string("error"))

            socket.send(subscribe("d", 4, token = "bad"))
            val unauthenticated = socket.await { it.string("id") == "d" }
            assertEquals("unauthenticated", unauthenticated.string("error"))

            // 单条订阅的未知 procedure / 认证错误没有影响仍存活的 b。
            socket.send(requestJson.encodeToString(Ack(3, "b")))
            socket.await { it.string("id") == "b" && it.string("revision") == "4" }

            socket.send(subscribe("b", 2))
            val duplicate = socket.await { it.string("id") == null && it.string("error") != null }
            assertEquals("invalid_request", duplicate.string("error"))
            socket.awaitClosed()
        } finally {
            client?.abort()
            server.cancelAndJoin()
        }
    }

    @Test
    fun perUserQuotaCountsSubscriptionsAndReleasesAfterUnsubscribe() = runBlocking {
        val ready = CompletableDeferred<Int>()
        val closed = Channel<SubscriptionClosed>(Channel.UNLIMITED)
        val server = launch(Dispatchers.Default) {
            kotandem(
                port = 0,
                authenticate = { token -> if (token == "good") Principal("user") else null },
                onReady = { ready.complete(it) },
                events = EventSink { event -> if (event is SubscriptionClosed) closed.trySend(event) },
                limits = ServerLimits(maxSubscriptions = 4, maxSubscriptionsPerUser = 2),
            ) {
                bindStream(procedure<Int, Int>("v1.test.echo")) { _, input, after ->
                    val next = (after ?: 0L) + 1
                    if (next <= 5) Change(next, input * 10 + next.toInt(), snapshot = after == null) else null
                }
            }
        }
        var client: JdkWebSocketClient? = null
        try {
            val port = withTimeout(10_000) { ready.await() }
            val socket = connectWebSocket(port)
            client = socket
            socket.send(subscribe("a", 1))
            socket.send(subscribe("b", 2))
            socket.await { it.string("id") == "a" && it.string("revision") == "1" }
            socket.await { it.string("id") == "b" && it.string("revision") == "1" }

            socket.send(subscribe("c", 3))
            val rejected = socket.await { it.string("id") == "c" }
            assertEquals("overloaded", rejected.string("error"))

            socket.send(requestJson.encodeToString(Unsubscribe("a")))
            withTimeout(10_000) {
                val statuses = mutableSetOf<Int>()
                while (499 !in statuses || 503 !in statuses) statuses += closed.receive().status
            }
            socket.send(subscribe("c", 3))
            val accepted = socket.await { it.string("id") == "c" && it.string("revision") == "1" }
            assertEquals("31", accepted.string("value"))

            socket.send(requestJson.encodeToString(Ack(1, "b")))
            socket.await { it.string("id") == "b" && it.string("revision") == "2" }
        } finally {
            client?.abort()
            server.cancelAndJoin()
        }
        Unit
    }
}
