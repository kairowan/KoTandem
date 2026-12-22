package io.kotandem.client.transport

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * Project Name: KoTandem
 * Class Name: OkHttpTransportTest
 * Description: 用回环服务验证 JVM 引擎拒绝重定向、接收订阅快照并限制消息大小。
 */
class OkHttpTransportTest {
    @Test
    fun subscriptionCountsSurviveReconnectAndConcurrentCancellation() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                webSocket("/sync/v1.test.resume") {
                    val start = (incoming.receive() as Frame.Text).readText()
                    if (start.contains(""""after":1""")) {
                        send("""{"revision":2,"value":8}""")
                    } else {
                        send("""{"revision":1,"snapshot":true,"value":7}""")
                        incoming.receive()
                        release.await()
                    }
                }
                webSocket("/sync/v1.test.stable") {
                    incoming.receive()
                    send("""{"revision":1,"snapshot":true,"value":9}""")
                    incoming.receive()
                    incoming.receiveCatching()
                }
            }
        }
        try {
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            val token = CompletableDeferred<String>()
            KoTandemClient("http://127.0.0.1:$port") { token.await() }.use { client ->
                withTimeout(10_000) {
                    val states = client.connectionState
                    val stable = launch { client.observe(procedure<Int, Int>("v1.test.stable"), 1).collect {} }
                    states.first { it.state == ConnectionState.CONNECTING }
                    token.complete("test")
                    states.first { it.connected == 1 }
                    val next = async {
                        client.observe(procedure<Int, Int>("v1.test.resume"), 1).take(2).toList()
                    }
                    states.first { it.connected == 2 }
                    release.complete(Unit)
                    val mixed = states.first { it.reconnecting == 1 }
                    assertEquals(ConnectionState.CONNECTED, mixed.state)
                    assertEquals(listOf(7, 8), next.await())
                    assertEquals(SubscriptionStatus(connected = 1, reconnects = 1), states.value)
                    stable.cancelAndJoin()
                    assertEquals(SubscriptionStatus(reconnects = 1), states.value)
                }
            }
        } finally {
            release.complete(Unit)
            server.stopSuspend(0, 2_000)
        }
    }

    @Test
    fun defaultEngineHandlesRpcAndSubscriptions() = runBlocking {
        platformHttpClient {}.use { assertIs<OkHttpConfig>(it.engine.config) }
        val method = procedure<Int, Int>("v1.test.echo")
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                post("/rpc/v1.test.echo") { call.respondRedirect("/other") }
                post("/rpc/v1.test.slow") {
                    delay(1_000)
                    call.respondText("7")
                }
                get("/other") { call.respondText("7") }
                webSocket("/sync/v1.test.echo") {
                    incoming.receive()
                    send("""{"revision":1,"snapshot":true,"value":7}""")
                }
                webSocket("/sync/v1.test.large") {
                    incoming.receive()
                    send(" ".repeat(65537))
                }
            }
        }
        try {
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            KoTandemClient.create("http://127.0.0.1:$port") {
                timeout { request = 200.milliseconds }
            }.use { client ->
                val failure = assertFailsWith<ClientFailure> {
                    client.call(procedure<Int, Int>("v1.test.slow"), 7)
                }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
            }
            KoTandemClient("http://127.0.0.1:$port") { "test" }.use { client ->
                val redirect = assertFailsWith<RpcFailure> { client.call(method, 7) }
                assertEquals(RpcError.UNKNOWN, redirect.error)
                withTimeout(10_000) {
                    assertEquals(7, client.observe(method, 7).first())
                    val large = procedure<Int, Int>("v1.test.large")
                    val failure = assertFailsWith<RpcFailure> { client.observe(large, 7).first() }
                    assertEquals(RpcError.TOO_LARGE, failure.error)
                }
            }
        } finally {
            server.stopSuspend(0, 2_000)
        }
    }
}
