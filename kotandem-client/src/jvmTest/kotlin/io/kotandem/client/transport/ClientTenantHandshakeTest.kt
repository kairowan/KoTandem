package io.kotandem.client.transport

import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.responseJson
import io.kotandem.core.context.withTenant
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.sync.subscription.Delivery
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Project Name: KoTandem
 * Class Name: ClientTenantHandshakeTest
 * Description: 用真实回环 WebSocket 验证单订阅与共享订阅握手携带租户头并按租户隔离连接。
 */
class ClientTenantHandshakeTest {
    @Test
    fun observeAndMultiplexedSendTenantHeaderOnWebSocketHandshake() = runBlocking {
        val singleHeaders = Channel<String?>(Channel.UNLIMITED)
        val multiplexHeaders = Channel<String?>(Channel.UNLIMITED)
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                webSocket("/sync/v1.test.watch") {
                    singleHeaders.trySend(call.request.headers[RpcHeaders.TENANT_ID])
                    try {
                        send(responseJson.encodeToString(Delivery(1, JsonPrimitive(7), snapshot = true)))
                        for (frame in incoming) continue
                    } catch (_: Exception) {
                    }
                }
                webSocket("/sync/multiplex") {
                    multiplexHeaders.trySend(call.request.headers[RpcHeaders.TENANT_ID])
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val message = responseJson.parseToJsonElement(frame.readText()).jsonObject
                            val id = message["id"]?.jsonPrimitive?.contentOrNull ?: continue
                            if ("token" !in message) continue
                            send(
                                responseJson.encodeToString(
                                    Delivery(1, JsonPrimitive(7), snapshot = true, id = id),
                                ),
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        try {
            server.startSuspend()
            val port = server.engine.resolvedConnectors().single().port
            val method = procedure<Int, Int>("v1.test.watch")
            KoTandemClient("http://127.0.0.1:$port") { "test" }.use { client ->
                assertEquals(7, withTenant("acme-1.eu") { client.observe(method, 1).first() })
                assertEquals(7, client.observe(method, 1).first())
                val first = async {
                    withTenant("acme-1.eu") { client.observeMultiplexed(method, 1).first() }
                }
                val second = async {
                    withTenant("globex") { client.observeMultiplexed(method, 2).first() }
                }
                assertEquals(7, withTimeout(15_000) { first.await() })
                assertEquals(7, withTimeout(15_000) { second.await() })
            }
            assertEquals("acme-1.eu", withTimeout(5_000) { singleHeaders.receive() })
            assertNull(withTimeout(5_000) { singleHeaders.receive() })
            val opened = listOf(
                withTimeout(5_000) { multiplexHeaders.receive() },
                withTimeout(5_000) { multiplexHeaders.receive() },
            )
            assertEquals(setOf<String?>("acme-1.eu", "globex"), opened.toSet())
        } finally {
            withContext(NonCancellable) { server.stopSuspend(500, 2_000) }
        }
    }
}
