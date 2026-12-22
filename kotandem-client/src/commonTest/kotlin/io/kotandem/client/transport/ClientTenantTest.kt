package io.kotandem.client.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.context.withTenant
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.Traceparent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.milliseconds

/**
 * Project Name: KoTandem
 * Class Name: ClientTenantTest
 * Description: 验证客户端从租户与请求上下文读取 X-Tenant-Id，缺失时不发送且插件不能覆盖。
 */
class ClientTenantTest {
    private val base = "https://example.com"

    @Test
    fun tenantIsSentFromTenantAndRequestContext() = runTest {
        val method = procedure<Int, Int>("v1.test.read")
        val seen = mutableListOf<String?>()
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    seen.add(request.headers[RpcHeaders.TENANT_ID])
                    respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {}.use { client ->
                withTenant("acme-1.eu") {
                    assertEquals(7, client.call(method, 1))
                }
                withRequestContext(
                    RequestContext("parent", "trace-1", procedure = method.name, tenantId = "globex"),
                ) {
                    assertEquals(7, client.call(method, 1))
                }
                withRequestContext(RequestContext("parent-2", "trace-2", procedure = method.name)) {
                    assertEquals(7, withTenant("nested") { client.call(method, 1) })
                }
            }
        }
        assertEquals(listOf<String?>("acme-1.eu", "globex", "nested"), seen)
    }

    @Test
    fun missingTenantDoesNotSendTenantHeader() = runTest {
        val method = procedure<Int, Int>("v1.test.read")
        val seen = mutableListOf<String?>()
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    seen.add(request.headers[RpcHeaders.TENANT_ID])
                    respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {}.use { client ->
                assertEquals(7, client.call(method, 1))
                withRequestContext(RequestContext("parent", "trace-1", procedure = method.name)) {
                    assertEquals(7, client.call(method, 1))
                }
            }
        }
        assertEquals(2, seen.size)
        assertNull(seen[0])
        assertNull(seen[1])
    }

    @Test
    fun tenantContextIsVisibleToPluginsAndSurvivesRetries() = runTest {
        val method = procedure<Int, Int>("v1.test.read", RpcMethodPolicy(readOnly = true))
        var attempts = 0
        val contexts = mutableListOf<String?>()
        val plugin = ClientPlugin { request, next ->
            contexts.add(request.context.tenantId)
            assertFailsWith<IllegalArgumentException> { request.header(RpcHeaders.TENANT_ID, "other") }
            assertFailsWith<IllegalArgumentException> { request.header("x-tenant-id", "other") }
            next()
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    assertEquals("acme-1.eu", request.headers[RpcHeaders.TENANT_ID])
                    assertNotNull(Traceparent.parse(assertNotNull(request.headers[RpcHeaders.TRACEPARENT])))
                    if (attempts == 1) {
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond("7")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                plugin(plugin)
                retry { initialDelay = 1.milliseconds }
            }.use { client ->
                val result = withTenant("acme-1.eu") { client.call(method, 1) }
                assertEquals(7, result)
            }
        }
        assertEquals(2, attempts)
        assertEquals(listOf<String?>("acme-1.eu", "acme-1.eu"), contexts)
    }

    @Test
    fun pluginCannotSetTenantHeaderWithoutTenantContext() {
        val request = ClientRequest(
            RequestContext("request", "trace", null, "v1.test.read"),
            "v1.test.read",
            1,
        )
        for (name in listOf(RpcHeaders.TENANT_ID, "x-tenant-id", "X-TENANT-ID")) {
            assertFailsWith<IllegalArgumentException> { request.header(name, "forged") }
        }
        request.header("X-Test", "enabled")
        assertEquals("enabled", request.extraHeaders["X-Test"])
    }
}
