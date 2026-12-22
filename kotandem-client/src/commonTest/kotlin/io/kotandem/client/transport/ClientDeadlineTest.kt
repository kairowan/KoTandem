package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private fun waitRealTime(time: Duration) {
    val start = TimeSource.Monotonic.markNow()
    while (start.elapsedNow() < time) { }
}

private fun slowIntSerializer(time: Duration): KSerializer<Int> = object : KSerializer<Int> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("SlowInt", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: Int) {
        waitRealTime(time)
        encoder.encodeInt(value)
    }

    override fun deserialize(decoder: Decoder): Int {
        waitRealTime(time)
        return decoder.decodeInt()
    }
}

/**
 * Project Name: KoTandem
 * Class Name: ClientDeadlineTest
 * Description: 验证逻辑调用期限覆盖全部挂起阶段，且不把外部取消误判为超时。
 */
class ClientDeadlineTest {
    private val base = "https://example.com"
    private val plain = procedure<Int, Int>("v1.test.plain")
    private val read = procedure<Int, Int>("v1.test.read", RpcMethodPolicy(readOnly = true))
    private val write = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))

    @Test
    fun slowTokenProviderIsBoundedByDeadline() = runTest {
        var requests = 0
        HttpClient(MockEngine) {
            engine { addHandler { requests++; respond("7") } }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
                token {
                    withContext(Dispatchers.Default) { delay(10.seconds) }
                    "token"
                }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.call(plain, 1) }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 100.milliseconds..3.seconds)
                assertEquals(0, requests)
                assertEquals(1L, client.metrics.value.failed)
                assertEquals(0L, client.metrics.value.cancelled)
            }
        }
    }

    @Test
    fun slowSessionRefreshIsBoundedByDeadline() = runTest {
        var requests = 0
        var refreshes = 0
        val session = ClientSession(SessionCredentials("user", "old", "grant")) {
            refreshes++
            withContext(Dispatchers.Default) { delay(10.seconds) }
            SessionCredentials("user", "new", "next-grant")
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    requests++
                    assertEquals("Bearer old", request.headers[HttpHeaders.Authorization])
                    respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
                session(session)
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.call(write, 1) }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 100.milliseconds..3.seconds)
                assertEquals(1, requests)
                assertEquals(1, refreshes)
            }
        }
    }

    @Test
    fun slowPluginIsBoundedByDeadline() = runTest {
        var requests = 0
        val plugin = ClientPlugin { _, next ->
            withContext(Dispatchers.Default) { delay(10.seconds) }
            next()
        }
        HttpClient(MockEngine) {
            engine { addHandler { requests++; respond("7") } }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
                plugin(plugin)
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.call(plain, 1) }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 100.milliseconds..3.seconds)
                assertEquals(0, requests)
            }
        }
    }

    @Test
    fun slowNetworkIsBoundedByDeadline() = runTest {
        var requests = 0
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    requests++
                    delay(10.seconds)
                    respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.call(plain, 1) }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 100.milliseconds..3.seconds)
                assertEquals(1, requests)
            }
        }
    }

    @Test
    fun retryBackoffIsBoundedByDeadline() = runTest {
        var requests = 0
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    requests++
                    respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
                retry { initialDelay = 10.seconds }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = withContext(Dispatchers.Default) {
                    assertFailsWith<ClientFailure> { client.call(read, 1) }
                }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 100.milliseconds..3.seconds)
                assertEquals(1, requests)
            }
        }
    }

    @Test
    fun slowRequestEncodingFailsAtDeadlineWithoutSending() = runTest {
        var requests = 0
        val slowEncode = Procedure("v1.test.slow_encode", slowIntSerializer(300.milliseconds), Int.serializer())
        HttpClient(MockEngine) {
            engine { addHandler { requests++; respond("7") } }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.call(slowEncode, 1) }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 250.milliseconds..3.seconds)
                assertEquals(0, requests)
            }
        }
    }

    @Test
    fun slowResponseDecodingFailsAtDeadline() = runTest {
        var requests = 0
        val slowDecode = Procedure("v1.test.slow_decode", Int.serializer(), slowIntSerializer(300.milliseconds))
        HttpClient(MockEngine) {
            engine { addHandler { requests++; respond("7") } }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 150.milliseconds }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.call(slowDecode, 1) }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() in 250.milliseconds..3.seconds)
                assertEquals(1, requests)
            }
        }
    }

    @Test
    fun externalCancellationStaysCancellation() = runTest {
        val started = CompletableDeferred<Unit>()
        HttpClient(MockEngine) {
            engine { addHandler { error("Unexpected network request") } }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 5.seconds }
                token {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }.use { client ->
                val job = async { client.call(plain, 1) }
                started.await()
                job.cancelAndJoin()
                assertFailsWith<CancellationException> { job.await() }
                assertEquals(ClientMetrics(cancelled = 1), client.metrics.value)
            }
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun virtualTimeRetryBackoffBeyondDeadlineStillSucceeds() = runTest {
        var requests = 0
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    requests++
                    if (requests < 3) {
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond("7")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                timeout { request = 1.seconds }
                retry { initialDelay = 5.seconds }
            }.use { client ->
                assertEquals(7, client.call(read, 1))
            }
        }
        assertEquals(3, requests)
        assertTrue(testScheduler.currentTime > 1_000)
    }
}
