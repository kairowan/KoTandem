package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: ClientRetryTest
 * Description: 检查重试范围、身份轮换与传输共用的尝试上限以及取消时的统计。
 */
class ClientRetryTest {
    private val base = "https://example.com"
    private val read = procedure<Int, Int>("v1.test.read")

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun boundsAttemptsAndOnlyReplaysExplicitlyIdempotentCalls() = runTest {
        var attempts = 0
        val invalid = procedure<Int, Int>("v1.test.invalid")
        val methods = mutableSetOf(read.name, invalid.name)
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    if (request.url.encodedPath.endsWith("invalid")) respond("bad")
                    else throw IOException("private")
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                retry(methods, keyedMethods = setOf("v1.test.write")) {
                    maxAttempts = 3
                    initialDelay = 100.milliseconds
                }
            }.use { client ->
                methods.clear()
                assertFailsWith<ClientFailure> { client.call(read, 1) }
                assertEquals(3, attempts)
                assertTrue(testScheduler.currentTime in 225..300)
                assertFailsWith<ClientFailure> { client.call(procedure<Int, Int>("v1.test.write"), 2) }
                assertEquals(4, attempts)
                assertEquals(ClientError.SERIALIZATION, assertFailsWith<ClientFailure> { client.call(invalid, 3) }.error)
                assertEquals(5, attempts)
                assertEquals(2L, client.metrics.value.retries)
                assertEquals(3L, client.metrics.value.completed)
                assertEquals(1.0, client.metrics.value.failureRate)
            }
        }
    }

    @Test
    fun refreshAndTransientRetryShareOneBudget() = runTest {
        var attempts = 0
        var refreshes = 0
        val session = ClientSession(SessionCredentials("user", "old", "one")) {
            refreshes++
            SessionCredentials("user", "new", "two")
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    when (attempts) {
                        1 -> respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                        2, 4, 5, 6 -> respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                        3 -> {
                            assertEquals("Bearer new", request.headers[HttpHeaders.Authorization])
                            respond("7")
                        }
                        else -> error("Too many attempts")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                session(session, setOf(read.name))
                retry(setOf(read.name))
            }.use { client ->
                assertEquals(7, client.call(read, 1))
                assertEquals(RpcError.UNAVAILABLE, assertFailsWith<RpcFailure> { client.call(read, 2) }.error)
                val metrics = client.metrics.value
                assertEquals(4L, metrics.retries)
                assertEquals(0.5, metrics.failureRate)
                assertTrue(metrics.totalDuration >= metrics.lastDuration)
                assertEquals(1, refreshes)
            }
        }
    }

    @Test
    fun cancellationDuringBackoffDoesNotSendAgainOrCountAsFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        var attempts = 0
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    attempts++
                    started.complete(Unit)
                    throw IOException()
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                retry(setOf(read.name)) { initialDelay = 2.seconds }
            }.use { client ->
                val job = launch { client.call(read, 1) }
                started.await()
                job.cancelAndJoin()
                assertEquals(1, attempts)
                assertEquals(ClientMetrics(cancelled = 1), client.metrics.value)
            }
        }
    }

    @Test
    fun idempotentWriteRefreshesSessionOnceAndReusesTheGeneratedKey() = runTest {
        val idempotentWrite = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
        val keys = mutableListOf<String>()
        val credentials = mutableListOf<String>()
        var attempts = 0
        var refreshes = 0
        val session = ClientSession(SessionCredentials("user", "old", "one")) {
            refreshes++
            SessionCredentials("user", "new", "two")
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    keys.add(assertNotNull(request.headers["Idempotency-Key"]))
                    credentials.add(assertNotNull(request.headers[HttpHeaders.Authorization]))
                    if (attempts == 1) {
                        respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                    } else {
                        respond("7")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                session(session)
            }.use { client ->
                assertEquals(7, client.call(idempotentWrite, 1))
            }
        }
        assertEquals(2, attempts)
        assertEquals(1, refreshes)
        assertEquals(listOf("Bearer old", "Bearer new"), credentials)
        assertEquals(keys.first(), keys.last())
        assertEquals(1, keys.distinct().size)
    }

    @Test
    fun idempotentWriteWithExplicitKeyRefreshesSessionAndReusesThatKey() = runTest {
        val idempotentWrite = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
        val keys = mutableListOf<String>()
        var attempts = 0
        var refreshes = 0
        val session = ClientSession(SessionCredentials("user", "old", "one")) {
            refreshes++
            SessionCredentials("user", "new", "two")
        }
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    attempts++
                    keys.add(assertNotNull(request.headers["Idempotency-Key"]))
                    if (attempts == 1) {
                        respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                    } else {
                        assertEquals("Bearer new", request.headers[HttpHeaders.Authorization])
                        respond("42")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                session(session)
            }.use { client ->
                assertEquals(42, client.call(idempotentWrite, 1, "fixed-key"))
            }
        }
        assertEquals(2, attempts)
        assertEquals(1, refreshes)
        assertEquals(listOf("fixed-key", "fixed-key"), keys)
    }

    @Test
    fun retryWithoutMethodListsOnlyTunesAttemptsAndBackoff() = runTest {
        val plain = procedure<Int, Int>("v1.test.plain")
        var readAttempts = 0
        var plainAttempts = 0
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    if (request.url.encodedPath.endsWith("read")) {
                        readAttempts++
                        respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                    } else {
                        plainAttempts++
                        throw IOException("private")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                retry {
                    maxAttempts = 1
                    initialDelay = 5.milliseconds
                }
            }.use { client ->
                assertFailsWith<RpcFailure> { client.call(read, 1) }
                assertFailsWith<ClientFailure> { client.call(plain, 1) }
            }
        }
        assertEquals(1, readAttempts)
        assertEquals(1, plainAttempts)
    }

    @Test
    fun maxAttemptsOneIncludesSessionRefreshReplay() = runTest {
        val idempotentWrite = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
        var attempts = 0
        var refreshes = 0
        val session = ClientSession(SessionCredentials("user", "old", "one")) {
            refreshes++
            SessionCredentials("user", "new", "two")
        }
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    attempts++
                    respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                }
            }
        }.use { shared ->
            KoTandemClient.create(base, shared) {
                session(session)
                retry { maxAttempts = 1 }
            }.use { client ->
                val failure = assertFailsWith<RpcFailure> { client.call(idempotentWrite, 1) }
                assertEquals(RpcError.UNAUTHENTICATED, failure.error)
            }
        }
        assertEquals(1, attempts)
        assertEquals(0, refreshes)
    }
}
