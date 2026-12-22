package io.kotandem.app.backend.routing

import io.kotandem.app.backend.repository.MemoryIdempotency
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.response.RawResponseCodec
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.contract.response.StandardResponseCodec
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.RouteParameter
import io.kotandem.contract.route.httpRoute
import io.kotandem.core.context.Principal
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.server.transport.kotandem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: HttpRoutingIntegrationTest
 * Description: 用真实回环 HTTP 验证分组路径、查询与正文、标准响应与 HTTP 幂等重放的双端一致。
 */
class HttpRoutingIntegrationTest {
    @Test
    fun groupedHttpRoutesShareGeneratedClientAndResponseCodec() = runBlocking {
        val login = procedure<Credentials, String>(
            "sample.http.login",
            RpcMethodPolicy(readOnly = true),
            httpRoute(
                HttpMethod.GET,
                "/login/{login}",
                RouteParameter("login", ParameterLocation.PATH),
                RouteParameter("password", ParameterLocation.QUERY),
            ),
        )
        val update = procedure<UpdateUserRequest, String>(
            "sample.http.update",
            RpcMethodPolicy(idempotent = true),
            httpRoute(HttpMethod.PUT, "/user", RouteParameter("username", ParameterLocation.BODY)),
        )
        val raw = procedure<Credentials, String>(
            "sample.http.raw",
            RpcMethodPolicy(responseCodec = RawResponseCodec),
            httpRoute(
                HttpMethod.GET,
                "/raw/{login}",
                RouteParameter("login", ParameterLocation.PATH),
                RouteParameter("password", ParameterLocation.QUERY),
            ),
        )
        val deny = procedure<Credentials, String>(
            "sample.http.deny",
            RpcMethodPolicy(),
            httpRoute(
                HttpMethod.GET,
                "/deny/{login}",
                RouteParameter("login", ParameterLocation.PATH),
                RouteParameter("password", ParameterLocation.QUERY),
            ),
        )
        var updates = 0
        var internalError: Throwable? = null
        val ready = CompletableDeferred<Int>()
        val server = launch {
            kotandem(
                port = 0,
                authenticate = { if (it == "secret") Principal("10001") else null },
                idempotency = MemoryIdempotency(),
                mapFailure = { error ->
                    internalError = error
                    null
                },
                onReady = { ready.complete(it) },
                defaultResponseCodec = StandardResponseCodec,
            ) {
                group("/api") {
                    group("/v1") {
                        bind(login) { _, input -> "${input.login}:${input.password}" }
                        bind(update) { _, input ->
                            updates += 1
                            input.username
                        }
                        bind(raw) { _, input -> "${input.login}:${input.password}" }
                        bind(deny) { _, _ -> throw RpcFailure(RpcError.FORBIDDEN) }
                    }
                }
            }
        }
        try {
            val port = withTimeout(10_000) { ready.await() }
            try { KoTandemClient.create("http://127.0.0.1:$port") {
                token { "secret" }
                routePrefix("/api/v1")
                responseCodec(StandardResponseCodec)
            }.use { client ->
                assertEquals("alice:pw", client.call(login, Credentials("alice", "pw")))
                assertEquals("Ada", client.call(update, UpdateUserRequest("Ada"), idempotencyKey = "http-1"))
                assertEquals("Ada", client.call(update, UpdateUserRequest("Ada"), idempotencyKey = "http-1"))
                assertEquals(1, updates)
                assertEquals("bob:pw", client.call(raw, Credentials("bob", "pw")))
                val failure = assertFailsWith<RpcFailure> { client.call(deny, Credentials("a", "b")) }
                assertEquals(RpcError.FORBIDDEN, failure.error)
            } } catch (error: RpcFailure) {
                throw AssertionError("HTTP call returned ${error.code}: ${internalError?.stackTraceToString()}", error)
            }
        } finally {
            server.cancelAndJoin()
        }
    }
}
