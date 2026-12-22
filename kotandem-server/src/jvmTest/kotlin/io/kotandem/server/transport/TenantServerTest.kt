package io.kotandem.server.transport

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.RouteParameter
import io.kotandem.contract.route.httpRoute
import io.kotandem.core.context.Principal
import io.kotandem.core.context.currentRequestContext
import io.kotandem.core.context.currentTenantOrNull
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.sync.subscription.Change
import io.kotandem.sync.subscription.Subscribe
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

private const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
private const val PARENT_ID = "00f067aa0ba902b7"
private const val TRACEPARENT = "00-$TRACE_ID-$PARENT_ID-01"

/** 发送带多个同名请求头的回环 RPC 请求，用于验证重复租户标识被拒绝。 */
private suspend fun postRpcWithHeaders(
    port: Int,
    procedure: String,
    body: String,
    headers: List<Pair<String, String>>,
): HttpResponse<String> {
    val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/rpc/$procedure"))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer good")
        .POST(HttpRequest.BodyPublishers.ofString(body))
    headers.forEach { (name, value) -> builder.header(name, value) }
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())
}

/**
 * Project Name: KoTandem
 * Class Name: TenantServerTest
 * Description: 用真实回环 RPC 与 HTTP 路由验证入站租户标识的校验、上下文传播和旧调用兼容。
 */
class TenantServerTest {
    @Test
    fun validTenantReachesAuthenticationAndHandlerWithoutEnteringCompletionEvents() = runBlocking {
        val tenant = "acme-1.eu"
        val authenticatedTenant = AtomicReference<String?>(null)
        val handledTenant = AtomicReference<String?>(null)
        val handledRequestTenant = AtomicReference<String?>(null)
        val completions = CopyOnWriteArrayList<RpcCompleted>()
        val traces = CopyOnWriteArrayList<RpcTrace>()
        withTestServer(
            authenticate = { token ->
                if (token == "good") {
                    authenticatedTenant.set(currentTenantOrNull()?.value)
                    Principal("user")
                } else {
                    null
                }
            },
            events = EventSink { event -> if (event is RpcCompleted) completions += event },
            onTrace = { traces += it },
            configure = {
                val echo = procedure<String, String>("v1.test.tenant")
                bind(echo) { _, value ->
                    handledTenant.set(currentTenantOrNull()?.value)
                    handledRequestTenant.set(currentRequestContext().tenantId)
                    value
                }
            },
        ) { port ->
            val response = postRpc(
                port,
                "v1.test.tenant",
                "\"hello\"",
                headers = mapOf(RpcHeaders.TENANT_ID to tenant),
            )
            assertEquals(200, response.statusCode())
            assertEquals("\"hello\"", response.body())
            assertEquals(tenant, authenticatedTenant.get())
            assertEquals(tenant, handledTenant.get())
            assertEquals(tenant, handledRequestTenant.get())

            val completion = completions.single()
            assertEquals(200, completion.status)
            assertEquals("v1.test.tenant", completion.procedure)
            val trace = traces.single()
            assertEquals(200, trace.status)
            assertFalse(completion.toString().contains(tenant))
            assertFalse(trace.toString().contains(tenant))
        }
    }

    @Test
    fun missingTenantHeaderKeepsLegacyContextWithoutTenant() = runBlocking {
        val handledTenant = AtomicReference<String?>("unset")
        val handledRequestTenant = AtomicReference<String?>("unset")
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                val echo = procedure<String, String>("v1.test.legacy")
                bind(echo) { _, value ->
                    handledTenant.set(currentTenantOrNull()?.value)
                    handledRequestTenant.set(currentRequestContext().tenantId)
                    value
                }
            },
        ) { port ->
            val response = postRpc(port, "v1.test.legacy", "\"hello\"")
            assertEquals(200, response.statusCode())
            assertEquals("\"hello\"", response.body())
            assertNull(handledTenant.get())
            assertNull(handledRequestTenant.get())
        }
    }

    @Test
    fun invalidAndDuplicateTenantHeadersRejectWithInvalidRequestWithoutEchoingValue() = runBlocking {
        val handled = AtomicInteger(0)
        val completions = CopyOnWriteArrayList<RpcCompleted>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            events = EventSink { event -> if (event is RpcCompleted) completions += event },
            configure = {
                val echo = procedure<String, String>("v1.test.tenant")
                bind(echo) { _, value ->
                    handled.incrementAndGet()
                    value
                }
            },
        ) { port ->
            for (invalid in listOf("acme corp", "tenant/1", "")) {
                val response = postRpc(
                    port,
                    "v1.test.tenant",
                    "\"ok\"",
                    headers = mapOf(RpcHeaders.TENANT_ID to invalid),
                )
                assertEquals(400, response.statusCode(), invalid)
                assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(response.body()).code)
                if (invalid.isNotEmpty()) assertFalse(response.body().contains(invalid))
            }
            val duplicate = postRpcWithHeaders(
                port,
                "v1.test.tenant",
                "\"ok\"",
                listOf(RpcHeaders.TENANT_ID to "acme", RpcHeaders.TENANT_ID to "globex"),
            )
            assertEquals(400, duplicate.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(duplicate.body()).code)
            assertFalse(duplicate.body().contains("acme"))
            assertFalse(duplicate.body().contains("globex"))
            assertEquals(0, handled.get())
            assertEquals(4, completions.size)
            assertTrue(completions.all { it.status == 400 })
            assertTrue(completions.none { it.toString().contains("acme corp") || it.toString().contains("globex") })
        }
    }

    @Test
    fun tenantHeaderCoexistsWithTraceparentAndDoesNotBypassTraceConflicts() = runBlocking {
        val handled = AtomicInteger(0)
        val handledTenant = AtomicReference<String?>(null)
        val handledTrace = AtomicReference<String?>(null)
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                val echo = procedure<String, String>("v1.test.tenant")
                bind(echo) { _, value ->
                    handled.incrementAndGet()
                    handledTenant.set(currentTenantOrNull()?.value)
                    handledTrace.set(currentRequestContext().traceId)
                    value
                }
            },
        ) { port ->
            val matching = postRpc(
                port,
                "v1.test.tenant",
                "\"ok\"",
                headers = mapOf(
                    RpcHeaders.TENANT_ID to "acme-1.eu",
                    RpcHeaders.TRACEPARENT to TRACEPARENT,
                    RpcHeaders.TRACE_ID to TRACE_ID,
                ),
            )
            assertEquals(200, matching.statusCode())
            assertEquals(TRACE_ID, matching.headers().firstValue(RpcHeaders.TRACE_ID).orElse(null))
            assertEquals("acme-1.eu", handledTenant.get())
            assertEquals(TRACE_ID, handledTrace.get())

            val conflict = postRpc(
                port,
                "v1.test.tenant",
                "\"ok\"",
                headers = mapOf(
                    RpcHeaders.TENANT_ID to "acme-1.eu",
                    RpcHeaders.TRACEPARENT to TRACEPARENT,
                    RpcHeaders.TRACE_ID to "other-trace",
                ),
            )
            assertEquals(400, conflict.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(conflict.body()).code)
            assertEquals(1, handled.get())

            val invalidTrace = postRpc(
                port,
                "v1.test.tenant",
                "\"ok\"",
                headers = mapOf(
                    RpcHeaders.TENANT_ID to "acme-1.eu",
                    RpcHeaders.TRACEPARENT to "00-not-a-valid-traceparent",
                ),
            )
            assertEquals(400, invalidTrace.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(invalidTrace.body()).code)
            assertEquals(1, handled.get())
        }
    }

    @Test
    fun tenantHeaderIsAppliedToHttpRoutesAndRejectsInvalidValues() = runBlocking {
        val handledTenant = AtomicReference<String?>(null)
        val handledRequestTenant = AtomicReference<String?>(null)
        val route = procedure<ErrorBody, String>(
            "v1.test.http.tenant",
            RpcMethodPolicy(readOnly = true),
            httpRoute(
                HttpMethod.GET,
                "/tenant/{id}",
                RouteParameter("code", ParameterLocation.PATH, "id"),
            ),
        )
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                bind(route) { _, input ->
                    handledTenant.set(currentTenantOrNull()?.value)
                    handledRequestTenant.set(currentRequestContext().tenantId)
                    input.code
                }
            },
        ) { port ->
            val response = httpRequest(
                port,
                "/tenant/42",
                token = "good",
                headers = mapOf(RpcHeaders.TENANT_ID to "globex"),
            )
            assertEquals(200, response.statusCode())
            assertEquals("\"42\"", response.body())
            assertEquals("globex", handledTenant.get())
            assertEquals("globex", handledRequestTenant.get())

            val invalid = httpRequest(
                port,
                "/tenant/42",
                token = "good",
                headers = mapOf(RpcHeaders.TENANT_ID to "globex corp"),
            )
            assertEquals(400, invalid.statusCode())
            assertEquals("invalid_request", responseJson.decodeFromString<ErrorBody>(invalid.body()).code)
        }
    }

    @Test
    fun tenantHeaderIsVisibleToSingleSubscriptionHandlers() = runBlocking {
        val handledTenant = AtomicReference<String?>(null)
        val handledRequestTenant = AtomicReference<String?>(null)
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                val watch = procedure<Int, Int>("v1.test.tenant.watch")
                bindStream(watch) { _, input, after ->
                    handledTenant.set(currentTenantOrNull()?.value)
                    handledRequestTenant.set(currentRequestContext().tenantId)
                    if (after == null) Change(1, input, snapshot = true) else null
                }
            },
        ) { port ->
            val socket = connectWebSocket(
                port,
                "/sync/v1.test.tenant.watch",
                headers = mapOf(RpcHeaders.TENANT_ID to "acme-1.eu"),
            )
            try {
                socket.send(requestJson.encodeToString(Subscribe("good", JsonPrimitive(7))))
                socket.await { it.string("revision") == "1" }
                assertEquals("acme-1.eu", handledTenant.get())
                assertEquals("acme-1.eu", handledRequestTenant.get())
            } finally {
                socket.abort()
            }
        }
    }

    @Test
    fun tenantHeaderIsVisibleToMultiplexSubscriptionHandlers() = runBlocking {
        val handledTenant = AtomicReference<String?>(null)
        val handledRequestTenant = AtomicReference<String?>(null)
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                val watch = procedure<Int, Int>("v1.test.tenant.watch")
                bindStream(watch) { _, input, after ->
                    handledTenant.set(currentTenantOrNull()?.value)
                    handledRequestTenant.set(currentRequestContext().tenantId)
                    if (after == null) Change(1, input, snapshot = true) else null
                }
            },
        ) { port ->
            val socket = connectWebSocket(
                port,
                "/sync/multiplex",
                headers = mapOf(RpcHeaders.TENANT_ID to "globex"),
            )
            try {
                val start = Subscribe("good", JsonPrimitive(7), null, "sub-1", "v1.test.tenant.watch")
                socket.send(requestJson.encodeToString(start))
                val frame = socket.await { it.string("revision") == "1" }
                assertEquals("sub-1", frame.string("id"))
                assertEquals("globex", handledTenant.get())
                assertEquals("globex", handledRequestTenant.get())
            } finally {
                socket.abort()
            }
        }
    }

    @Test
    fun invalidTenantHeaderOnSubscriptionRejectsWithErrorFrame() = runBlocking {
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                val watch = procedure<Int, Int>("v1.test.tenant.watch")
                bindStream(watch) { _, input, _ -> Change(1, input, snapshot = true) }
            },
        ) { port ->
            for (path in listOf("/sync/v1.test.tenant.watch", "/sync/multiplex")) {
                val socket = connectWebSocket(
                    port,
                    path,
                    headers = mapOf(RpcHeaders.TENANT_ID to "acme corp"),
                )
                try {
                    val error = socket.await { it.string("error") != null }
                    assertEquals("invalid_request", error.string("error"), path)
                } finally {
                    socket.abort()
                }
            }
        }
    }

    @Test
    fun idempotencyReplayIsIsolatedByTenant() = runBlocking {
        val calls = AtomicInteger()
        val method = procedure<Int, Int>(
            "v1.tenant.idempotent",
            RpcMethodPolicy(idempotent = true),
        )
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("caller") else null },
            idempotency = testIdempotencyStore(),
            configure = { bind(method) { _, value -> calls.incrementAndGet(); value } },
        ) { port ->
            val first = postRpc(
                port, method.name, "1", idempotencyKey = "same-key",
                headers = mapOf(RpcHeaders.TENANT_ID to "tenant-a"),
            )
            val replay = postRpc(
                port, method.name, "1", idempotencyKey = "same-key",
                headers = mapOf(RpcHeaders.TENANT_ID to "tenant-a"),
            )
            val otherTenant = postRpc(
                port, method.name, "1", idempotencyKey = "same-key",
                headers = mapOf(RpcHeaders.TENANT_ID to "tenant-b"),
            )
            assertEquals(200, first.statusCode())
            assertEquals(200, replay.statusCode())
            assertEquals(200, otherTenant.statusCode())
            assertEquals("true", replay.headers().firstValue(IDEMPOTENT_REPLAYED_HEADER).orElse(""))
            assertEquals("", otherTenant.headers().firstValue(IDEMPOTENT_REPLAYED_HEADER).orElse(""))
        }
        assertEquals(2, calls.get())
    }

    @Test
    fun tenantAccessRejectsUnrelatedPrincipal() = runBlocking {
        val method = procedure<Int, Int>("v1.tenant.guard")
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("caller") else null },
            tenantAccess = { actor, tenant -> actor.subject == "caller" && tenant.value == "allowed" },
            configure = { bind(method) { _, value -> value } },
        ) { port ->
            val allowed = postRpc(
                port, method.name, "1", headers = mapOf(RpcHeaders.TENANT_ID to "allowed"),
            )
            val denied = postRpc(
                port, method.name, "1", headers = mapOf(RpcHeaders.TENANT_ID to "other"),
            )
            val noTenant = postRpc(port, method.name, "1")
            assertEquals(200, allowed.statusCode())
            assertEquals(403, denied.statusCode())
            assertEquals(200, noTenant.statusCode())
        }
    }
}
