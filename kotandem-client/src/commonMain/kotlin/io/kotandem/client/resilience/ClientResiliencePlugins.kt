package io.kotandem.client.resilience

import io.kotandem.client.transport.ClientPlugin
import io.kotandem.client.transport.ClientRequest
import io.kotandem.client.transport.ClientResponse
import io.kotandem.core.resilience.Bulkhead
import io.kotandem.core.resilience.CircuitBreaker
import io.kotandem.core.resilience.CircuitOutcome

/** 为每个网络尝试套用共享熔断器；5xx 计为失败，4xx 忽略，其余成功，异常按熔断器语义传播。 */
class CircuitBreakerClientPlugin(
    private val breaker: CircuitBreaker,
    private val classify: (ClientResponse) -> CircuitOutcome = { response ->
        when {
            response.status >= 500 -> CircuitOutcome.FAILURE
            response.status >= 400 -> CircuitOutcome.IGNORE
            else -> CircuitOutcome.SUCCESS
        }
    },
) : ClientPlugin {
    override suspend fun intercept(request: ClientRequest, next: suspend () -> ClientResponse): ClientResponse =
        breaker.execute(classify) { next() }
}

/** 为每个网络尝试套用共享舱壁；并发耗尽或等待超时抛出 [io.kotandem.core.resilience.BulkheadRejectedException]。 */
class BulkheadClientPlugin(private val bulkhead: Bulkhead) : ClientPlugin {
    override suspend fun intercept(request: ClientRequest, next: suspend () -> ClientResponse): ClientResponse =
        bulkhead.execute { next() }
}
