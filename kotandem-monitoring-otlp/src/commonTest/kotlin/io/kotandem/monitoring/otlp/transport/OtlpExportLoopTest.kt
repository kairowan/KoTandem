package io.kotandem.monitoring.otlp.transport

import io.kotandem.monitoring.export.OtlpJsonTransport
import io.kotandem.monitoring.lifecycle.Monitoring
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: OtlpExportLoopTest
 * Description: 验证 OTLP 周期导出的首次发送、失败后继续与取消边界。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OtlpExportLoopTest {
    @Test
    fun exportsImmediatelyAndContinuesAfterFailuresUntilCancelled() = runTest {
        var attempts = 0
        var failures = 0
        val monitoring = Monitoring(backgroundScope) {}
        val transport = OtlpJsonTransport {
            attempts += 1
            if (attempts == 2) error("collector unavailable")
        }
        val job = startOtlpExport(monitoring, transport, intervalMillis = 1_000) { failures += 1 }
        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, failures)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, attempts)
        job.cancel()
    }
}
