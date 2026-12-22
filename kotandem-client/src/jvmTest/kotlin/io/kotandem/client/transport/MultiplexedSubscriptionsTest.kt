package io.kotandem.client.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.sync.subscription.Delivery
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.websocket.Frame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.io.IOException

/** 受控共享连接端点：发送前等待闸门，测试可观察发送顺序、模拟慢写端并取消连接。 */
private class ControlledEndpoint(gate: CompletableDeferred<Unit>) : MultiplexEndpoint {
    val incoming = Channel<Frame>(Channel.UNLIMITED)
    val sent = Channel<String>(Channel.UNLIMITED)
    private val sendGate = gate

    override suspend fun send(text: String) {
        sendGate.await()
        sent.send(text)
    }

    override suspend fun receive(): Frame = incoming.receive()

    override fun cancel() {
        incoming.cancel()
    }
}

private fun frameField(text: String, name: String): String? =
    (responseJson.parseToJsonElement(text).jsonObject[name] as? JsonPrimitive)?.contentOrNull

private suspend fun ControlledEndpoint.awaitSent(count: Int): List<String> {
    val frames = mutableListOf<String>()
    withTimeout(5_000) {
        repeat(count) { frames.add(sent.receive()) }
    }
    return frames
}

private fun testSubscriptions(endpoint: MultiplexEndpoint, capacity: Int): MultiplexedSubscriptions =
    MultiplexedSubscriptions(
        HttpClient(MockEngine) {
            engine {
                addHandler { error("Controlled endpoint must be used instead of HTTP transport") }
            }
        },
        "ws://127.0.0.1:1",
        socketFactory = { endpoint },
        outboundCapacity = capacity,
    )

/**
 * 测试有界出站队列的背压、慢消费者处理和取消后的关键帧语义。
 */
class MultiplexedSubscriptionsTest {
    @Test
    fun outboundQueueIsBoundedAndBackpressuresWithoutDroppingFrames() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val endpoint = ControlledEndpoint(gate)
        val mux = testSubscriptions(endpoint, capacity = 2)
        try {
            val first = mux.subscribe("a", "v1.test.watch", JsonPrimitive(1), null, "token", coroutineContext)
            yield()
            val second = mux.subscribe("b", "v1.test.watch", JsonPrimitive(2), null, "token", coroutineContext)
            val third = mux.subscribe("c", "v1.test.watch", JsonPrimitive(3), null, "token", coroutineContext)
            val fourth = async {
                mux.subscribe("d", "v1.test.watch", JsonPrimitive(4), null, "token", coroutineContext)
            }
            yield()
            assertFalse(fourth.isCompleted, "队列满时 subscribe 应挂起而不是丢帧或无限增长")
            assertEquals(setOf("a", "b", "c", "d"), first.connection.attempts.keys)

            gate.complete(Unit)
            withTimeout(5_000) { fourth.await() }
            val frames = endpoint.awaitSent(4)
            assertEquals(listOf("a", "b", "c", "d"), frames.map { frameField(it, "id") })
            assertEquals(second.connection, first.connection)
            assertEquals(third.connection, first.connection)
            first.connection.shutdown()
        } finally {
            mux.close()
        }
    }

    @Test
    fun cancelledQueuedSubscribeRemovesOnlyItsOwnAttempt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val endpoint = ControlledEndpoint(gate)
        val mux = testSubscriptions(endpoint, capacity = 2)
        try {
            val first = mux.subscribe("a", "v1.test.watch", JsonPrimitive(1), null, "token", coroutineContext)
            yield()
            mux.subscribe("b", "v1.test.watch", JsonPrimitive(2), null, "token", coroutineContext)
            mux.subscribe("c", "v1.test.watch", JsonPrimitive(3), null, "token", coroutineContext)
            val pending = async {
                mux.subscribe("d", "v1.test.watch", JsonPrimitive(4), null, "token", coroutineContext)
            }
            yield()
            assertFalse(pending.isCompleted)
            pending.cancel()
            withTimeout(5_000) { pending.join() }
            assertEquals(setOf("a", "b", "c"), first.connection.attempts.keys)

            gate.complete(Unit)
            val frames = endpoint.awaitSent(3)
            assertEquals(listOf("a", "b", "c"), frames.map { frameField(it, "id") })
            assertNull(endpoint.sent.tryReceive().getOrNull())
            first.connection.shutdown()
        } finally {
            mux.close()
        }
    }

    @Test
    fun cancelledUnsubscribeStillEnqueuesItsControlFrame() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val endpoint = ControlledEndpoint(gate)
        val mux = testSubscriptions(endpoint, capacity = 1)
        try {
            val first = mux.subscribe("a", "v1.test.watch", JsonPrimitive(1), null, "token", coroutineContext)
            yield()
            val second = mux.subscribe("b", "v1.test.watch", JsonPrimitive(2), null, "token", coroutineContext)
            val cleanup = launch { mux.unsubscribe(second) }
            yield()
            assertFalse("b" in first.connection.attempts)
            // 取消收集协程后，Unsubscribe 仍须在有界等待内占位并发出，不能静默丢弃。
            cleanup.cancel()
            yield()
            gate.complete(Unit)
            withTimeout(5_000) { cleanup.join() }
            val frames = endpoint.awaitSent(3)
            assertEquals(listOf("a", "b"), frames.take(2).map { frameField(it, "id") })
            assertEquals(second.id, frameField(frames[2], "unsubscribe"))
            first.connection.shutdown()
        } finally {
            mux.close()
        }
    }

    @Test
    fun slowConsumerOverflowsItsSingleFrameBufferWithAnError() = runBlocking {
        val endpoint = ControlledEndpoint(CompletableDeferred<Unit>().also { it.complete(Unit) })
        val mux = testSubscriptions(endpoint, capacity = 4)
        try {
            val attempt = mux.subscribe("a", "v1.test.watch", JsonPrimitive(1), null, "token", coroutineContext)
            yield()
            mux.deliver(attempt.connection, Delivery(revision = 1, value = JsonPrimitive(1), snapshot = true, id = "a"))
            val overflow = assertFailsWith<IOException> {
                mux.deliver(attempt.connection, Delivery(revision = 2, value = JsonPrimitive(2), id = "a"))
            }
            assertEquals("Subscription buffer overflow", overflow.message)
            val buffered = withTimeout(5_000) { attempt.deliveries.receive() }
            assertEquals(1L, buffered.revision)
            attempt.connection.shutdown()
        } finally {
            mux.close()
        }
    }
}
