package io.kotandem.server.transport

import io.kotandem.core.context.Principal
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/**
 * Project Name: KoTandem
 * Class Name: MetricsEndpointTest
 * Description: 用真实回环 HTTP 验证受保护指标出口的认证、角色拒绝、方法限制、HEAD 与响应头。
 */
class MetricsEndpointTest {
    @Test
    fun metricsRequiresBearerAdminRoleAndHandlesMethodsAndHeaders() = runBlocking {
        val exports = AtomicInteger(0)
        val body = "# HELP kotandem_rpc_total RPC calls\nkotandem_rpc_total 3\n"
        withTestServer(
            authenticate = { token ->
                when (token) {
                    "admin" -> Principal("root", roles = setOf("admin"))
                    "user" -> Principal("user")
                    else -> null
                }
            },
            prometheus = {
                exports.incrementAndGet()
                body
            },
        ) { port ->
            val anonymous = httpRequest(port, "/metrics")
            assertEquals(401, anonymous.statusCode())
            assertEquals("""{"code":"unauthenticated"}""", anonymous.body())
            assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElse(null))
            assertNoStore(anonymous)

            val invalid = httpRequest(port, "/metrics", token = "bad")
            assertEquals(401, invalid.statusCode())
            assertNoStore(invalid)

            val forbidden = httpRequest(port, "/metrics", token = "user")
            assertEquals(403, forbidden.statusCode())
            assertEquals("""{"code":"forbidden"}""", forbidden.body())
            assertNoStore(forbidden)
            assertEquals(0, exports.get())

            val ok = httpRequest(port, "/metrics", token = "admin")
            assertEquals(200, ok.statusCode())
            assertEquals(body, ok.body())
            assertEquals("text/plain; version=0.0.4; charset=utf-8", ok.headers().firstValue("Content-Type").orElse(null))
            assertNoStore(ok)
            assertEquals(1, exports.get())

            val head = httpRequest(port, "/metrics", method = "HEAD", token = "admin")
            assertEquals(200, head.statusCode())
            assertEquals("", head.body())
            assertEquals("text/plain; version=0.0.4; charset=utf-8", head.headers().firstValue("Content-Type").orElse(null))
            assertNoStore(head)

            val post = httpRequest(port, "/metrics", method = "POST", token = "admin")
            assertEquals(405, post.statusCode())
            assertEquals("GET, HEAD", post.headers().firstValue("Allow").orElse(null))
            assertEquals("""{"code":"method_not_allowed"}""", post.body())
            assertNoStore(post)

            val anonymousPost = httpRequest(port, "/metrics", method = "POST")
            assertEquals(401, anonymousPost.statusCode())
            assertNoStore(anonymousPost)
        }
    }

    @Test
    fun metricsEndpointIsAbsentWithoutExporterAndHonorsCustomPolicy() = runBlocking {
        withTestServer(authenticate = { Principal("user") }) { port ->
            val absent = httpRequest(port, "/metrics", token = "anything")
            assertEquals(404, absent.statusCode())
        }

        withTestServer(
            authenticate = { token -> if (token == "auditor") Principal("auditor") else null },
            prometheus = { "kotandem_ready 1\n" },
            metricsAllowed = { it.subject == "auditor" },
        ) { port ->
            val allowed = httpRequest(port, "/metrics", token = "auditor")
            assertEquals(200, allowed.statusCode())
            assertEquals("kotandem_ready 1\n", allowed.body())
            assertNoStore(allowed)
        }
    }

    private fun assertNoStore(response: HttpResponse<String>) {
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
    }
}
