package io.kotandem.server.transport

import io.kotandem.core.change.ChangeFeed
import io.kotandem.core.change.PollingChangeFeed
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ChangeFeedTest
 * Description: 验证统一变更来源到 ChangeSignal 的监听补读和分区唤醒。
 */
class ChangeFeedTest {
    @Test
    fun feedListeningAndPartitionsWakeSubscribers() = runTest {
        val signal = ChangeSignal(3) { it.length % 3 }
        val initial = (0..2).map { signal.beforeQuery(it) }
        var notified: List<Deferred<Unit>>? = null
        val feed = object : ChangeFeed {
            override suspend fun listen(onListening: () -> Unit, onChange: (Set<Int>?) -> Unit) {
                onListening()
                notified = listOf(signal.beforeQuery(1), signal.beforeQuery(2))
                onChange(setOf(1, 2))
            }
        }
        signal.listen(feed)
        assertTrue(initial.all { it.isCompleted })
        assertTrue(notified?.all { it.isCompleted } == true)
        assertFalse(signal.beforeQuery(0).isCompleted)
        assertFalse(signal.beforeQuery(1).isCompleted)
    }

    @Test
    fun pollingFeedUsesVirtualTimeUntilCancelled() = runTest {
        val signal = ChangeSignal(1)
        val beforeListening = signal.beforeQuery(0)
        val job = launch { signal.listen(PollingChangeFeed(1_000)) }
        runCurrent()
        assertTrue(beforeListening.isCompleted)
        val first = signal.beforeQuery(0)
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(first.isCompleted)
        job.cancel()
    }
}
