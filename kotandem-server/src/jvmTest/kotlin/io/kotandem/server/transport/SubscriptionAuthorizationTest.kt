package io.kotandem.server.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.sync.subscription.Ack
import io.kotandem.sync.subscription.Change
import io.kotandem.sync.subscription.Subscribe
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

/**
 * Project Name: KoTandem
 * Class Name: SubscriptionAuthorizationTest
 * Description: 验证旧单订阅与共享订阅在发送前重新认证、复核方法权限并重新执行带资源授权的读取。
 */
class SubscriptionAuthorizationTest {
    @Test
    fun singleSubscriptionRejectsDeniedTenantBeforeSnapshot() = runBlocking {
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            tenantAccess = { _, tenant -> tenant.value == "allowed" },
            configure = {
                val method = procedure<Int, Int>("v1.test.watch")
                bindStream(method) { _, input, _ -> Change(1, input, snapshot = true) }
            },
        ) { port ->
            val denied = connectWebSocket(
                port, "/sync/v1.test.watch", mapOf(RpcHeaders.TENANT_ID to "denied"),
            )
            try {
                denied.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7))))
                val error = denied.await { it.string("error") != null }
                assertEquals(RpcError.FORBIDDEN.code, error.string("error"))
                denied.awaitClosed()
            } finally {
                denied.abort()
            }
            val allowed = connectWebSocket(
                port, "/sync/v1.test.watch", mapOf(RpcHeaders.TENANT_ID to "allowed"),
            )
            try {
                allowed.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7))))
                assertEquals("7", allowed.await { it.string("revision") == "1" }.string("value"))
            } finally {
                allowed.abort()
            }
        }
    }

    @Test
    fun singleSubscriptionRechecksMethodPermissionBeforeSending() = runBlocking {
        val permitted = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTestServer(
            authenticate = { token ->
                if (token != "good") null
                else Principal("user", permissions = if (permitted.get()) setOf("read") else emptySet())
            },
            configure = {
                val method = procedure<Int, Int>("v1.test.watch", RpcMethodPolicy(permissions = setOf("read")))
                bindStream(method) { _, input, after ->
                    when (after) {
                        null -> Change(1, input, snapshot = true)
                        1L -> {
                            entered.complete(Unit)
                            release.await()
                            Change(2, input * 10)
                        }
                        else -> null
                    }
                }
            },
        ) { port ->
            val socket = connectWebSocket(port, "/sync/v1.test.watch")
            try {
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7))))
                val first = socket.await { it.string("revision") == "1" }
                assertEquals("7", first.string("value"))
                socket.send(requestJson.encodeToString(Ack(1)))
                withTimeout(10_000) { entered.await() }
                permitted.set(false)
                release.complete(Unit)
                val error = socket.await { it.string("error") != null }
                assertEquals(RpcError.FORBIDDEN.code, error.string("error"))
                assertTrue(socket.pendingRevisions().none { it == "2" })
                socket.awaitClosed()
            } finally {
                socket.abort()
            }
        }
    }

    @Test
    fun singleSubscriptionRechecksResourcePermissionBeforeSending() = runBlocking {
        val allowed = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user", permissions = setOf("read")) else null },
            configure = {
                val method = procedure<Int, Int>("v1.test.watch", RpcMethodPolicy(permissions = setOf("read")))
                bindStream(method) { _, input, after ->
                    if (!allowed.get()) throw RpcFailure(RpcError.FORBIDDEN)
                    when (after) {
                        null -> Change(1, input, snapshot = true)
                        1L -> {
                            entered.complete(Unit)
                            release.await()
                            Change(2, input * 10)
                        }
                        else -> null
                    }
                }
            },
        ) { port ->
            val socket = connectWebSocket(port, "/sync/v1.test.watch")
            try {
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7))))
                socket.await { it.string("revision") == "1" }
                socket.send(requestJson.encodeToString(Ack(1)))
                withTimeout(10_000) { entered.await() }
                allowed.set(false)
                release.complete(Unit)
                val error = socket.await { it.string("error") != null }
                assertEquals(RpcError.FORBIDDEN.code, error.string("error"))
                assertTrue(socket.pendingRevisions().none { it == "2" })
                socket.awaitClosed()
            } finally {
                socket.abort()
            }
        }
    }

    @Test
    fun multiplexSubscriptionRechecksMethodPermissionBeforeSending() = runBlocking {
        val permitted = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTestServer(
            authenticate = { token ->
                if (token != "good") null
                else Principal("user", permissions = if (permitted.get()) setOf("read") else emptySet())
            },
            configure = {
                val method = procedure<Int, Int>("v1.test.watch", RpcMethodPolicy(permissions = setOf("read")))
                bindStream(method) { _, input, after ->
                    when (after) {
                        null -> Change(1, input, snapshot = true)
                        1L -> {
                            entered.complete(Unit)
                            release.await()
                            Change(2, input * 10)
                        }
                        else -> null
                    }
                }
            },
        ) { port ->
            val socket = connectWebSocket(port)
            try {
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7), null, "a", "v1.test.watch")))
                socket.await { it.string("id") == "a" && it.string("revision") == "1" }
                socket.send(requestJson.encodeToString(Ack(1, "a")))
                withTimeout(10_000) { entered.await() }
                permitted.set(false)
                release.complete(Unit)
                val error = socket.await { it.string("id") == "a" && it.string("error") != null }
                assertEquals(RpcError.FORBIDDEN.code, error.string("error"))
                assertTrue(socket.pendingRevisions().none { it == "2" })

                // 单条订阅被拒只移除该 id，共享连接仍可继续注册其他订阅。
                permitted.set(true)
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(8), null, "b", "v1.test.watch")))
                val next = socket.await { it.string("id") == "b" && it.string("revision") == "1" }
                assertEquals("8", next.string("value"))
            } finally {
                socket.abort()
            }
        }
    }

    @Test
    fun multiplexSubscriptionRechecksResourcePermissionBeforeSending() = runBlocking {
        val allowed = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user", permissions = setOf("read")) else null },
            configure = {
                val method = procedure<Int, Int>("v1.test.watch", RpcMethodPolicy(permissions = setOf("read")))
                bindStream(method) { _, input, after ->
                    if (!allowed.get()) throw RpcFailure(RpcError.FORBIDDEN)
                    when (after) {
                        null -> Change(1, input, snapshot = true)
                        1L -> {
                            entered.complete(Unit)
                            release.await()
                            Change(2, input * 10)
                        }
                        else -> null
                    }
                }
            },
        ) { port ->
            val socket = connectWebSocket(port)
            try {
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7), null, "a", "v1.test.watch")))
                socket.await { it.string("id") == "a" && it.string("revision") == "1" }
                socket.send(requestJson.encodeToString(Ack(1, "a")))
                withTimeout(10_000) { entered.await() }
                allowed.set(false)
                release.complete(Unit)
                val error = socket.await { it.string("id") == "a" && it.string("error") != null }
                assertEquals(RpcError.FORBIDDEN.code, error.string("error"))
                assertTrue(socket.pendingRevisions().none { it == "2" })
            } finally {
                socket.abort()
            }
        }
    }
}
