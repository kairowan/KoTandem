package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

/**
 * Project Name: KoTandem
 * Class Name: ClientTest
 * Description: 验证地址限制、每次调用的凭证以及共享客户端的配置与生命周期。
 */
class ClientTest {
    @Test
    fun rejectsUnsafeBaseUrlsBeforeReadingToken() {
        for (url in listOf("http://example.com", "https://user@example.com", "http://127.0.0.1.example.com")) {
            assertFailsWith<IllegalArgumentException> { KoTandemClient(url) { fail() } }
        }
    }

    @Test
    fun concurrentReadRejectionsShareOneRotationAndWritesAreNeverRepeated() = runTest {
        val both = CompletableDeferred<Unit>()
        val first = CompletableDeferred<Unit>()
        var writes = 0
        var rotations = 0
        val session = ClientSession(SessionCredentials("id", "old", "one")) { token ->
            assertEquals("one", token)
            rotations++
            SessionCredentials("id", "new", "two")
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val access = request.headers[HttpHeaders.Authorization]
                    if (request.url.encodedPath.endsWith("write")) {
                        writes++
                    } else if (access == "Bearer old") {
                        if (first.complete(Unit)) both.await() else both.complete(Unit)
                    } else {
                        assertEquals("Bearer new", access)
                        return@addHandler respond("42")
                    }
                    respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                }
            }
        }.use { shared ->
            val read = procedure<Int, Int>("v1.test.read")
            KoTandemClient("https://example.com", session, setOf(read.name), httpClient = shared).use { client ->
                assertEquals(listOf(42, 42), List(2) { async { client.call(read, 1) } }.awaitAll())
                assertFailsWith<RpcFailure> { client.call(procedure<Int, Int>("v1.test.write"), 2) }
            }
        }
        assertEquals(1, writes)
        assertEquals(1, rotations)
    }

    @Test
    fun injectedClientKeepsItsConfigurationAndRemainsUsableAfterClose() = runTest {
        val base = "https://example.com"
        val method = procedure<Int, Int>("v1.test.echo")
        HttpClient(MockEngine) {
            expectSuccess = true
            defaultRequest { header("X-Application", "test") }
            engine {
                addHandler { request ->
                    assertEquals("test", request.headers["X-Application"])
                    when (request.headers[HttpHeaders.Authorization]) {
                        "Bearer first" -> {
                            assertEquals("/rpc/v1.test.echo", request.url.encodedPath)
                            respond("7")
                        }
                        "Bearer second" -> respond("""{"code":"forbidden"}""", HttpStatusCode.Forbidden)
                        null -> {
                            assertEquals("/original", request.url.encodedPath)
                            respond("missing", HttpStatusCode.NotFound)
                        }
                        else -> fail("Unexpected authorization header")
                    }
                }
            }
        }.use { shared ->
            var credential = "first"
            KoTandemClient(base, httpClient = shared) { credential }.use { client ->
                assertEquals(7, client.call(method, 7))
                credential = "second"
                val failure = assertFailsWith<RpcFailure> { client.call(method, 8) }
                assertEquals(RpcError.FORBIDDEN, failure.error)
            }
            assertFailsWith<ClientRequestException> { shared.get("$base/original") }
        }
    }
}
