package io.kotandem.monitoring.otlp.transport

import io.kotandem.monitoring.export.OtlpJsonTransport
import io.kotandem.monitoring.lifecycle.Monitoring
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 在 [CoroutineScope] 内周期导出 [Monitoring] 的追踪快照，返回可取消的 [Job]。
 *
 * 首次导出立即执行；导出失败时调用 [onFailure] 并在下一个间隔继续，取消仍正常传播。
 * 失败回调收到原始异常，调用方不得记录凭据或请求正文。
 */
fun CoroutineScope.startOtlpExport(
    monitoring: Monitoring,
    transport: OtlpJsonTransport,
    intervalMillis: Long = 15_000,
    onFailure: (Throwable) -> Unit = {},
): Job {
    require(intervalMillis > 0) { "Invalid OTLP export interval" }
    return launch {
        while (isActive) {
            try {
                exportTraceSnapshot(monitoring, transport)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                onFailure(failure)
            }
            delay(intervalMillis)
        }
    }
}
