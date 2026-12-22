package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.sync.subscription.Delivery
import io.kotandem.sync.subscription.SubscriptionIds
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

private fun delivery(
    id: String,
    revision: Long? = null,
    value: Int? = null,
    snapshot: Boolean = false,
    error: String? = null,
): String = responseJson.encodeToString(
    Delivery(revision, value?.let { JsonPrimitive(it) }, snapshot, error, id),
)

/**
 * Project Name: KoTandem
 * Class Name: MultiplexClientTest
 * Description: 用 Ktor 回环服务验证共享连接多订阅、独立注销与错误隔离、重连游标及会话刷新。
 */
class MultiplexClientTest {
    @Test
    fun flowsShareOneConnectionAndUnsubscribeIndependently() {
        runBlocking {
            val active = AtomicInteger(0)
            val subscriptions = Channel<JsonObject>(Channel.UNLIMITED)
            val unsubscribed = Channel<String>(Channel.UNLIMITED)
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(WebSockets)
                routing {
                    webSocket("/sync/multiplex") {
                        active.incrementAndGet()
                        val inputs = mutableMapOf<String, Int>()
                        try {
                            for (frame in incoming) {
                                if (frame !is Frame.Text) continue
                                val message = Json.parseToJsonElement(frame.readText()).jsonObject
                                val unsubscribe = message.string("unsubscribe")
                                if (unsubscribe != null) {
                                    unsubscribed.trySend(unsubscribe)
                                    continue
                                }
                                val id = message.string("id") ?: continue
                                when {
                                    message.containsKey("token") -> {
                                        val input = message.int("input") ?: 0
                                        inputs[id] = input
                                        subscriptions.trySend(message)
                                        send(delivery(id, revision = 1, value = input * 100 + 1, snapshot = true))
                                    }
                                    else -> {
                                        val revision = message.long("revision") ?: 0
                                        val input = inputs[id] ?: 0
                                        if (revision in 1..4) {
                                            send(delivery(id, revision = revision + 1, value = input * 100 + revision.toInt() + 1))
                                        }
                                    }
                                }
                            }
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                val method = procedure<Int, Int>("v1.test.mux")
                KoTandemClient("http://127.0.0.1:$port") { "test" }.use { client ->
                    val first = Channel<Int>(Channel.UNLIMITED)
                    val second = Channel<Int>(Channel.UNLIMITED)
                    val firstJob = launch { client.observeMultiplexed(method, 1).collect { first.send(it) } }
                    val secondJob = launch { client.observeMultiplexed(method, 2).collect { second.send(it) } }
                    try {
                        val seen = withTimeout(10_000) {
                            listOf(subscriptions.receive(), subscriptions.receive())
                        }
                        assertEquals(setOf(1, 2), seen.map { it.int("input") }.toSet())
                        assertTrue(seen.all { it.string("procedure") == method.name })
                        val ids = seen.map { it.string("id") }
                        assertTrue(ids.all { it != null && SubscriptionIds.isValid(it) })
                        assertEquals(2, ids.toSet().size)
                        assertEquals(1, active.get())

                        assertEquals(101, withTimeout(10_000) { first.receive() })
                        assertEquals(201, withTimeout(10_000) { second.receive() })
                        assertEquals(102, withTimeout(10_000) { first.receive() })
                        assertEquals(202, withTimeout(10_000) { second.receive() })

                        val firstId = seen.first { it.int("input") == 1 }.string("id")
                        firstJob.cancelAndJoin()
                        assertEquals(firstId, withTimeout(10_000) { unsubscribed.receive() })

                        var latest = 202
                        withTimeout(10_000) {
                            while (true) {
                                val value = second.receive()
                                if (value > latest) {
                                    latest = value
                                    break
                                }
                            }
                        }
                        assertTrue(latest >= 203)
                        assertEquals(1, active.get())
                        secondJob.cancelAndJoin()
                        withTimeout(10_000) { while (active.get() != 0) delay(20) }
                    } finally {
                        firstJob.cancelAndJoin()
                        secondJob.cancelAndJoin()
                    }
                }
            } finally {
                server.stopSuspend(0, 2_000)
            }
        }
    }

    @Test
    fun errorEndsOnlyTheAffectedFlowAndKeepsSharedConnection() {
        runBlocking {
            val active = AtomicInteger(0)
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(WebSockets)
                routing {
                    webSocket("/sync/multiplex") {
                        active.incrementAndGet()
                        val inputs = mutableMapOf<String, Int>()
                        try {
                            for (frame in incoming) {
                                if (frame !is Frame.Text) continue
                                val message = Json.parseToJsonElement(frame.readText()).jsonObject
                                val id = message.string("id") ?: continue
                                when {
                                    message.containsKey("token") -> {
                                        val input = message.int("input") ?: 0
                                        inputs[id] = input
                                        when (input) {
                                            13 -> send(delivery(id, error = "forbidden"))
                                            14 -> send(delivery(id, error = "unauthenticated"))
                                            else -> send(delivery(id, revision = 1, value = input * 100 + 1, snapshot = true))
                                        }
                                    }
                                    !message.containsKey("unsubscribe") -> {
                                        val revision = message.long("revision") ?: 0
                                        val input = inputs[id] ?: 0
                                        if (input !in setOf(13, 14) && revision in 1..3) {
                                            send(delivery(id, revision = revision + 1, value = input * 100 + revision.toInt() + 1))
                                        }
                                    }
                                }
                            }
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                val method = procedure<Int, Int>("v1.test.mux")
                KoTandemClient("http://127.0.0.1:$port") { "test" }.use { client ->
                    val bad = CompletableDeferred<Throwable?>()
                    val badJob = launch {
                        try {
                            client.observeMultiplexed(method, 13).collect { }
                            bad.complete(null)
                        } catch (error: Throwable) {
                            bad.complete(error)
                        }
                    }
                    val good = Channel<Int>(Channel.UNLIMITED)
                    val goodJob = launch { client.observeMultiplexed(method, 7).collect { good.send(it) } }
                    try {
                        val failure = assertIs<RpcFailure>(withTimeout(10_000) { bad.await() })
                        assertEquals(RpcError.FORBIDDEN, failure.error)
                        assertEquals(701, withTimeout(10_000) { good.receive() })
                        assertEquals(702, withTimeout(10_000) { good.receive() })
                        assertEquals(1, active.get())
                        badJob.join()

                        val later = Channel<Int>(Channel.UNLIMITED)
                        val laterJob = launch { client.observeMultiplexed(method, 8).collect { later.send(it) } }
                        try {
                            assertEquals(801, withTimeout(10_000) { later.receive() })
                            assertEquals(1, active.get())
                        } finally {
                            laterJob.cancelAndJoin()
                        }
                        goodJob.cancelAndJoin()
                        withTimeout(10_000) { while (active.get() != 0) delay(20) }
                    } finally {
                        badJob.cancelAndJoin()
                        goodJob.cancelAndJoin()
                    }
                }
            } finally {
                server.stopSuspend(0, 2_000)
            }
        }
    }

    @Test
    fun reconnectResumesFromLastDeliveredCursorAndDeduplicates() {
        runBlocking {
            val total = AtomicInteger(0)
            val attempts = Channel<JsonObject>(Channel.UNLIMITED)
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(WebSockets)
                routing {
                    webSocket("/sync/multiplex") {
                        val index = total.incrementAndGet()
                        loop@ for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val message = Json.parseToJsonElement(frame.readText()).jsonObject
                            val id = message.string("id") ?: continue
                            when {
                                message.containsKey("token") -> {
                                    attempts.trySend(message)
                                    if (index == 1) {
                                        send(delivery(id, revision = 1, value = 10, snapshot = true))
                                    } else {
                                        // 故意重发已确认版本，确认客户端不会重复交付或破坏序号。
                                        send(delivery(id, revision = 2, value = 20))
                                    }
                                }
                                message.containsKey("unsubscribe") -> Unit
                                else -> {
                                    val revision = message.long("revision") ?: 0
                                    if (index == 1) {
                                        when (revision) {
                                            1L -> send(delivery(id, revision = 2, value = 20))
                                            2L -> {
                                                close(CloseReason(CloseReason.Codes.NORMAL, "reconnect"))
                                                break@loop
                                            }
                                        }
                                    } else if (revision == 2L) {
                                        send(delivery(id, revision = 3, value = 30))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                val method = procedure<Int, Int>("v1.test.mux")
                KoTandemClient("http://127.0.0.1:$port") { "test" }.use { client ->
                    val values = withTimeout(15_000) { client.observeMultiplexed(method, 5).take(3).toList() }
                    assertEquals(listOf(10, 20, 30), values)
                    val seen = withTimeout(10_000) { listOf(attempts.receive(), attempts.receive()) }
                    assertEquals(null, seen[0]["after"])
                    assertEquals(2, seen[1].long("after")?.toInt())
                    assertEquals(seen[0].string("id"), seen[1].string("id"))
                    assertEquals(2, total.get())
                }
            } finally {
                server.stopSuspend(0, 2_000)
            }
        }
    }

    @Test
    fun sessionRefreshesWhenOneSubscriptionIsRejected() {
        runBlocking {
            val tokens = Channel<String>(Channel.UNLIMITED)
            val ids = Channel<String>(Channel.UNLIMITED)
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(WebSockets)
                routing {
                    webSocket("/sync/multiplex") {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val message = Json.parseToJsonElement(frame.readText()).jsonObject
                            val id = message.string("id") ?: continue
                            when {
                                message.containsKey("token") -> {
                                    tokens.trySend(message.string("token").orEmpty())
                                    ids.trySend(id)
                                    if (message.string("token") == "old") {
                                        send(delivery(id, error = "unauthenticated"))
                                    } else {
                                        send(delivery(id, revision = 1, value = 7, snapshot = true))
                                    }
                                }
                                message.containsKey("unsubscribe") -> Unit
                                else -> {
                                    if (message.long("revision") == 1L) send(delivery(id, revision = 2, value = 8))
                                }
                            }
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                val session = ClientSession(SessionCredentials("id", "old", "one")) {
                    SessionCredentials("id", "new", "two")
                }
                val method = procedure<Int, Int>("v1.test.mux")
                KoTandemClient("http://127.0.0.1:$port", session = session).use { client ->
                    val values = withTimeout(15_000) { client.observeMultiplexed(method, 1).take(2).toList() }
                    assertEquals(listOf(7, 8), values)
                }
                assertEquals("old", withTimeout(10_000) { tokens.receive() })
                assertEquals("new", withTimeout(10_000) { tokens.receive() })
                assertEquals(withTimeout(10_000) { ids.receive() }, withTimeout(10_000) { ids.receive() })
            } finally {
                server.stopSuspend(0, 2_000)
            }
        }
    }

    @Test
    fun eachCollectorOfAColdFlowGetsItsOwnSubscriptionId() {
        runBlocking {
            val subscriptions = Channel<JsonObject>(Channel.UNLIMITED)
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                install(WebSockets)
                routing {
                    webSocket("/sync/multiplex") {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val message = Json.parseToJsonElement(frame.readText()).jsonObject
                            val id = message.string("id") ?: continue
                            if (message.containsKey("token")) {
                                subscriptions.trySend(message)
                                val input = message.int("input") ?: 0
                                send(delivery(id, revision = 1, value = input * 100 + 1, snapshot = true))
                            }
                        }
                    }
                }
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                KoTandemClient("http://127.0.0.1:$port") { "test" }.use { client ->
                    val flow = client.observeMultiplexed(procedure<Int, Int>("v1.test.mux"), 1)
                    val values = withTimeout(10_000) {
                        listOf(async { flow.first() }, async { flow.first() }).awaitAll()
                    }
                    assertEquals(listOf(101, 101), values)
                    val seen = withTimeout(10_000) {
                        listOf(subscriptions.receive(), subscriptions.receive())
                    }
                    assertEquals(2, seen.map { it.string("id") }.toSet().size)
                }
            } finally {
                server.stopSuspend(0, 2_000)
            }
        }
    }
}
