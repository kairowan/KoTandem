package io.kotandem.client.transport

import io.kotandem.contract.codec.procedure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

/**
 * Project Name: KoTandem
 * Class Name: IdempotentRpcClientTest
 * Description: 验证幂等键只附在声明的方法上，并在自动与手工重试之间保持不变。
 */
class IdempotentRpcClientTest {
    private val write = procedure<Int, Int>("v1.test.write")
    private val read = procedure<Int, Int>("v1.test.read")

    @Test
    fun fixedKeySurvivesTransientRetryAndOtherMethodsStayPlain() = runTest {
        val keys = mutableListOf<String?>()
        var writes = 0
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val key = request.headers["Idempotency-Key"]
                    assertEquals("Bearer token", request.headers[HttpHeaders.Authorization])
                    keys.add(key)
                    if (request.url.encodedPath.endsWith(write.name)) {
                        if (++writes == 1) {
                            respond("""{"code":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                        } else {
                            respond("7")
                        }
                    } else {
                        respond("3")
                    }
                }
            }
        }.use { shared ->
            KoTandemClient.create("https://example.com", shared) {
                token { "token" }
                retry(keyedMethods = setOf(write.name)) {
                    maxAttempts = 2
                    initialDelay = 1.milliseconds
                }
            }.use { client ->
                val idempotent = IdempotentRpcClient(client, write, "fixed-key")
                assertEquals(7, idempotent.call(write, 1))
                assertEquals(3, idempotent.call(read, 2))
            }
        }
        assertEquals(listOf("fixed-key", "fixed-key", null), keys)
        assertEquals(2, writes)
    }

    @Test
    fun explicitKeyReuseAndInvalidKeysAreHandledLocally() = runTest {
        val keys = mutableListOf<String?>()
        HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    keys.add(request.headers["Idempotency-Key"])
                    respond("7")
                }
            }
        }.use { shared ->
            KoTandemClient.create("https://example.com", shared) { token { "token" } }.use { client ->
                assertEquals(7, client.call(write, 1, "manual-key"))
                assertEquals(7, client.call(write, 1, "manual-key"))
                assertFailsWith<IllegalArgumentException> { client.call(write, 1, "bad key") }
                assertFailsWith<IllegalArgumentException> { IdempotentRpcClient(client, write, "") }
            }
        }
        assertEquals(listOf<String?>("manual-key", "manual-key"), keys)
    }
}
