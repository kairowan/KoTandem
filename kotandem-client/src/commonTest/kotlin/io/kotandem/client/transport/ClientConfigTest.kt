package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: ClientConfigTest
 * Description: 验证超时配置、凭证校验、响应读取上限和本地故障映射。
 */
class ClientConfigTest {
    private val base = "https://example.com"
    private val method = procedure<Int, String>("v1.test.echo")

    @Test
    fun rejectsInvalidLimitsAndConflictingIdentitySources() {
        val session = ClientSession(SessionCredentials("user", "a", "b")) { fail() }
        val invalid = listOf<ClientConfig.() -> Unit>(
            { maxResponseBytes = 0 },
            { retry(setOf(method.name)) { maxAttempts = 0 } },
            { retry(setOf(method.name)) { initialDelay = 31.seconds } },
            { retry(setOf(method.name), setOf(method.name)) },
            {
                session(session, setOf(method.name))
                retry(keyedMethods = setOf(method.name))
            },
            { timeout { request = Duration.ZERO } },
            { timeout { connect = Duration.INFINITE } },
            { timeout { socket = 1.microseconds } },
            {
                token { "a" }
                session(session)
            },
            {
                session(session)
                token { "a" }
            },
        )
        for (configure in invalid) {
            assertFailsWith<IllegalArgumentException> { KoTandemClient.create(base, configure = configure) }
        }
    }

    @Test
    fun bothTransportsRejectInvalidCredentialsBeforeConnecting() = runTest {
        HttpClient(MockEngine) {
            engine { addHandler { fail("Unexpected network request") } }
        }.use { shared ->
            for (value in listOf("", "a b", "a\r\nb", "a\u007f", "令牌", "a".repeat(1025))) {
                KoTandemClient.create(base, shared) { token { value } }.use { client ->
                    val rpc = assertFailsWith<RpcFailure> { client.call(method, 1) }
                    val stream = assertFailsWith<RpcFailure> { client.observe(method, 1).first() }
                    assertEquals(RpcError.UNAUTHENTICATED, rpc.error)
                    assertEquals(rpc.error, stream.error)
                }
            }
        }
    }

    @Test
    fun limitsBytesBeforeDecodingSuccessAndFailureBodies() = runTest {
        val openBody = ByteChannel(autoFlush = true)
        openBody.writeStringUtf8("123456")
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val limits = assertNotNull(request.getCapabilityOrNull(HttpTimeoutCapability))
                    assertEquals(2000L, limits.connectTimeoutMillis)
                    assertTrue(limits.requestTimeoutMillis!! in 1..3000)
                    assertEquals(4000L, limits.socketTimeoutMillis)
                    when (request.url.encodedPath) {
                        "/rpc/v1.test.echo" -> respond("\"林\"")
                        "/rpc/v1.test.large" -> respond(openBody)
                        else -> respond("{}", HttpStatusCode.Forbidden, headersOf(HttpHeaders.ContentLength, "6"))
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                maxResponseBytes = 5
                timeout {
                    connect = 2.seconds
                    request = 3.seconds
                    socket = 4.seconds
                }
            }.use { client ->
                for (name in listOf("large", "error")) {
                    val failure = assertFailsWith<ClientFailure> {
                        client.call(procedure<Int, String>("v1.test.$name"), 1)
                    }
                    assertEquals(ClientError.RESPONSE_TOO_LARGE, failure.error)
                }
                assertEquals("林", client.call(method, 1))
            }
        }
    }

    @Test
    fun classifiesTransportAndCodecFailuresWithoutSwallowingCancellation() = runTest {
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    when (request.url.encodedPath.substringAfterLast('.')) {
                        "request" -> throw HttpRequestTimeoutException(request)
                        "connect" -> throw ConnectTimeoutException("private")
                        "socket" -> throw SocketTimeoutException("private")
                        "network" -> throw IOException("private")
                        "cancel" -> throw CancellationException("cancelled")
                        "utf8" -> respond(byteArrayOf(-1))
                        else -> respond("not-json")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient(base, shared).use { client ->
                suspend fun call(name: String) = client.call(procedure<Int, Int>("v1.test.$name"), 1)
                for ((name, error) in mapOf(
                    "request" to ClientError.REQUEST_TIMEOUT,
                    "connect" to ClientError.CONNECT_TIMEOUT,
                    "socket" to ClientError.SOCKET_TIMEOUT,
                    "network" to ClientError.NETWORK,
                    "utf8" to ClientError.SERIALIZATION,
                    "json" to ClientError.SERIALIZATION,
                )) {
                    val failure = assertFailsWith<KoTandemException> { call(name) }
                    assertEquals(error.code, failure.message)
                    assertNotNull(failure.cause)
                }
                assertFailsWith<CancellationException> { call("cancel") }
            }
        }
    }
}
