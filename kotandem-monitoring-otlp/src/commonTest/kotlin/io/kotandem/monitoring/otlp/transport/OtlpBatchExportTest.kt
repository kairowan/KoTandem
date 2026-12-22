package io.kotandem.monitoring.otlp.transport

import io.kotandem.core.logging.RpcCompleted
import io.kotandem.monitoring.export.OtlpJsonTransport
import io.kotandem.monitoring.lifecycle.Monitoring
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: OtlpBatchExportTest
 * Description: 验证 OTLP 增量批导出、重试预算、失败隔离、有界队列和关闭排空。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OtlpBatchExportTest {
    private fun rpc(traceId: String) = RpcCompleted(200, 5, "req-$traceId", traceId, "user.get")
    private val traceA = "a".repeat(32)
    private val traceB = "b".repeat(32)
    private val traceC = "c".repeat(32)

    @Test
    fun exportsOnlyNewSpansAtEachInterval() = runTest {
        val monitor = Monitoring(backgroundScope, 16) {}
        val payloads = mutableListOf<String>()
        val exporter = OtlpBatchExporter(
            backgroundScope,
            monitor,
            OtlpJsonTransport { payloads += it },
            OtlpExportPolicy(intervalMillis = 100, shutdownTimeoutMillis = 1_000),
        )
        monitor.record(rpc(traceA))
        monitor.record(rpc(traceB))
        assertEquals(2L, monitor.traceSnapshot().sequence)
        exporter.start()
        runCurrent()

        assertEquals(1, payloads.size)
        assertTrue(traceA in payloads.single())
        assertTrue(traceB in payloads.single())
        assertEquals(2L, exporter.stats.value.sentSpans)

        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, payloads.size)

        monitor.record(rpc(traceC))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(2, payloads.size)
        assertTrue(traceC in payloads.last())
        assertFalse(traceA in payloads.last())
        assertEquals(3L, exporter.stats.value.sentSpans)
        exporter.close()
    }

    @Test
    fun retriesWithinBudgetThenIsolatesAFailedBatch() = runTest {
        val monitor = Monitoring(backgroundScope, 16) {}
        val payloads = mutableListOf<String>()
        val exporter = OtlpBatchExporter(
            backgroundScope,
            monitor,
            OtlpJsonTransport { payload ->
                payloads += payload
                if (payloads.size <= 3) error("collector unavailable")
            },
            OtlpExportPolicy(
                intervalMillis = 100,
                maxAttempts = 3,
                retryBackoffMillis = 10,
                maxRetryBackoffMillis = 20,
                shutdownTimeoutMillis = 1_000,
            ),
        )
        monitor.record(rpc(traceA))
        exporter.start()
        runCurrent()
        advanceTimeBy(10)
        runCurrent()
        advanceTimeBy(20)
        runCurrent()

        assertEquals(3, payloads.size)
        assertEquals(1L, exporter.stats.value.failedBatches)
        assertEquals(1L, exporter.stats.value.droppedSpans)
        assertEquals(2L, exporter.stats.value.retryAttempts)

        monitor.record(rpc(traceB))
        advanceTimeBy(70)
        runCurrent()
        assertEquals(4, payloads.size)
        assertTrue(traceB in payloads.last())
        assertEquals(1L, exporter.stats.value.sentBatches)
        assertFalse(traceB in payloads.first())
        exporter.close()
    }

    @Test
    fun boundedQueueDropsExcessBatchesAndCloseDrainsAcceptedWork() = runTest {
        val gate = CompletableDeferred<Unit>()
        val payloads = mutableListOf<String>()
        val monitor = Monitoring(backgroundScope, 16) {}
        val exporter = OtlpBatchExporter(
            backgroundScope,
            monitor,
            OtlpJsonTransport { payload ->
                payloads += payload
                if (payloads.size == 1) gate.await()
            },
            OtlpExportPolicy(
                intervalMillis = 10,
                queueCapacity = 1,
                maxAttempts = 1,
                shutdownTimeoutMillis = 1_000,
            ),
        )
        exporter.start()
        runCurrent()
        monitor.record(rpc(traceA))
        advanceTimeBy(10)
        runCurrent()
        monitor.record(rpc(traceB))
        advanceTimeBy(10)
        runCurrent()
        monitor.record(rpc(traceC))
        advanceTimeBy(10)
        runCurrent()

        assertTrue(exporter.stats.value.droppedBatches >= 1)
        assertTrue(exporter.stats.value.droppedSpans >= 1)
        val closing = launch { exporter.close() }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        closing.join()
        assertEquals(2, payloads.size)
        assertTrue(traceB in payloads.last())
        assertEquals(2L, exporter.stats.value.sentSpans)
    }
}
