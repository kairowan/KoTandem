package io.kotandem.client.resilience

import io.kotandem.client.transport.ClientRequest
import io.kotandem.client.transport.ClientResponse
import io.kotandem.core.context.RequestContext
import io.kotandem.core.resilience.Bulkhead
import io.kotandem.core.resilience.BulkheadRejectedException
import io.kotandem.core.resilience.CircuitBreaker
import io.kotandem.core.resilience.CircuitBreakerConfig
import io.kotandem.core.resilience.CircuitOpenException
import io.kotandem.core.resilience.CircuitState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: ClientResiliencePluginTest
 * Description: 验证客户端熔断和舱壁插件按网络响应与并发许可执行既有韧性组件。
 */
class ClientResiliencePluginTest {
    private fun request(): ClientRequest =
        ClientRequest(RequestContext("req-1", "trace-1", null, "v1.test"), "v1.test", 1)

    @Test
    fun circuitCountsServerFailuresIgnoresClientErrorsAndRejectsWhenOpen() = runTest {
        val breaker = CircuitBreaker(
            "client",
            CircuitBreakerConfig(failureThreshold = 2, recoveryTimeout = 1.seconds),
        )
        val plugin = CircuitBreakerClientPlugin(breaker)
        val request = request()
        assertEquals(500, plugin.intercept(request) { ClientResponse(500, "") }.status)
        assertEquals(CircuitState.CLOSED, breaker.state())
        assertEquals(404, plugin.intercept(request) { ClientResponse(404, "") }.status)
        assertEquals(CircuitState.CLOSED, breaker.state())
        plugin.intercept(request) { ClientResponse(500, "") }
        assertEquals(CircuitState.OPEN, breaker.state())
        assertFailsWith<CircuitOpenException> { plugin.intercept(request) { ClientResponse(200, "") } }
    }

    @Test
    fun bulkheadRejectsSecondAttemptWhileFirstIsInFlight() = runTest {
        val plugin = BulkheadClientPlugin(Bulkhead("client", maxConcurrent = 1))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coroutineScope {
            val first = launch {
                plugin.intercept(request()) {
                    entered.complete(Unit)
                    release.await()
                    ClientResponse(200, "")
                }
            }
            entered.await()
            assertFailsWith<BulkheadRejectedException> {
                plugin.intercept(request()) { ClientResponse(200, "") }
            }
            release.complete(Unit)
            first.join()
        }
    }
}
