package io.kotandem.server.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.core.context.Principal
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.rpc.call.RpcResponse
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

/**
 * Project Name: KoTandem
 * Class Name: RpcAuthorizationTest
 * Description: 验证服务端拦截器短路响应编码，以及幂等重放前以重新认证身份复核角色与权限。
 */
class RpcAuthorizationTest {
    @Test
    fun interceptorShortCircuitReturnsJsonOnlyAfterAuthenticationAndRouting() = runBlocking {
        val intercepted = AtomicInteger(0)
        val handled = AtomicInteger(0)
        val interceptor = RpcInterceptor { _, _ ->
            intercepted.incrementAndGet()
            RpcResponse("\"blocked\"")
        }
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            interceptors = listOf(interceptor),
            configure = {
                val method = procedure<Int, Int>("v1.test.guarded")
                bind(method) { _, value ->
                    handled.incrementAndGet()
                    value
                }
            },
        ) { port ->
            val anonymous = postRpc(port, "v1.test.guarded", "7", token = null)
            assertEquals(401, anonymous.statusCode())
            val unknown = postRpc(port, "v1.test.unknown", "7")
            assertEquals(404, unknown.statusCode())
            assertEquals(0, intercepted.get())

            val short = postRpc(port, "v1.test.guarded", "7")
            assertEquals(200, short.statusCode())
            assertEquals("\"blocked\"", short.body())
            assertEquals(
                "application/json",
                short.headers().firstValue("Content-Type").orElse("").substringBefore(';').trim(),
            )
            assertEquals(1, intercepted.get())
            assertEquals(0, handled.get())
        }
    }

    @Test
    fun idempotentReplayRechecksCurrentRolesAndPermissions() = runBlocking {
        val admin = AtomicBoolean(true)
        val canWrite = AtomicBoolean(true)
        val writes = AtomicInteger(0)
        withTestServer(
            authenticate = { token ->
                when (token) {
                    "good" -> Principal(
                        "user",
                        sessionId = "session-1",
                        roles = if (admin.get()) setOf("admin") else emptySet(),
                        permissions = if (canWrite.get()) setOf("write") else emptySet(),
                    )
                    "other" -> Principal(
                        "other",
                        sessionId = "session-2",
                        roles = setOf("admin"),
                        permissions = setOf("write"),
                    )
                    else -> null
                }
            },
            idempotency = testIdempotencyStore(),
            configure = {
                val write = procedure<Int, Int>(
                    "v1.test.write",
                    RpcMethodPolicy(roles = setOf("admin"), permissions = setOf("write"), idempotent = true),
                )
                bind(write) { _, value ->
                    writes.incrementAndGet()
                    value * 2
                }
            },
        ) { port ->
            val first = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals(200, first.statusCode())
            assertEquals("10", first.body())
            assertEquals(1, writes.get())

            // 权限被撤销后，同一键的既有成功响应不能再作为无授权调用方的重放结果。
            canWrite.set(false)
            val deniedPermission = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals(403, deniedPermission.statusCode())
            assertEquals("forbidden", responseJson.decodeFromString<ErrorBody>(deniedPermission.body()).code)
            assertNull(deniedPermission.headers().firstValue("Idempotent-Replayed").orElse(null))
            assertEquals(1, writes.get())

            canWrite.set(true)
            admin.set(false)
            val deniedRole = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals(403, deniedRole.statusCode())
            assertEquals("forbidden", responseJson.decodeFromString<ErrorBody>(deniedRole.body()).code)
            assertEquals(1, writes.get())

            admin.set(true)
            val replay = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals(200, replay.statusCode())
            assertEquals("10", replay.body())
            assertEquals("true", replay.headers().firstValue("Idempotent-Replayed").orElse(null))
            assertEquals(1, writes.get())

            // 另一主体即使复用同一个键，也按身份隔离作用域并重新执行。
            val other = postRpc(port, "v1.test.write", "5", token = "other", idempotencyKey = "key-1")
            assertEquals(200, other.statusCode())
            assertEquals("10", other.body())
            assertNull(other.headers().firstValue("Idempotent-Replayed").orElse(null))
            assertEquals(2, writes.get())
        }
    }
}
