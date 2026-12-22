package io.kotandem.core.resilience

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * 执行 [block]，失败时用失败原因调用 [fallback] 返回降级结果。
 * 真正的协程取消直接传播，不执行降级；局部超时等 CancellationException 若当前协程仍活跃则按失败降级。
 * 降级自身抛出的异常作为主异常，原异常附加为 suppressed 后向上传播。
 */
suspend fun <T> withFallback(
    fallback: suspend (Throwable) -> T,
    block: suspend () -> T,
): T {
    try {
        return block()
    } catch (error: Throwable) {
        if (error is CancellationException && !currentCoroutineContext().isActive) throw error
        try {
            return fallback(error)
        } catch (fallbackError: Throwable) {
            if (fallbackError !== error) fallbackError.addSuppressed(error)
            throw fallbackError
        }
    }
}

/**
 * 经熔断器保护调用 [block]，被熔断拒绝或调用失败时执行 [fallback] 降级。
 * 降级发生在熔断器之外：降级结果不反馈为成功，降级异常不改变熔断计数；真正的取消不触发降级。
 */
suspend fun <T> CircuitBreaker.executeOrFallback(
    fallback: suspend (Throwable) -> T,
    classify: (T) -> CircuitOutcome = { CircuitOutcome.SUCCESS },
    block: suspend () -> T,
): T = withFallback(fallback) { execute(classify, block) }
