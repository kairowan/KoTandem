package io.kotandem.core.resilience

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: BulkheadTest
 * Description: 验证舱壁的并发限制、有界等待、超时拒绝、取消归还和按键隔离。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BulkheadTest {
    @Test
    fun rejectsBeyondConcurrencyWithoutWaiting() = runTest {
        val bulkhead = Bulkhead("db", maxConcurrent = 1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            bulkhead.execute {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val rejected = assertFailsWith<BulkheadRejectedException> { bulkhead.execute { "no" } }
        assertFalse(rejected.timedOut)
        release.complete(Unit)
        holder.join()
        assertEquals("ok", bulkhead.execute { "ok" })
    }

    @Test
    fun boundedQueueWaitsAndRejectsWhenQueueIsFull() = runTest {
        val bulkhead = Bulkhead("db", maxConcurrent = 1, maxWaiting = 1)
        val firstStarted = CompletableDeferred<Unit>()
        val firstRelease = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondRelease = CompletableDeferred<Unit>()
        val first = launch {
            bulkhead.execute {
                firstStarted.complete(Unit)
                firstRelease.await()
            }
        }
        firstStarted.await()
        val second = launch {
            bulkhead.execute {
                secondStarted.complete(Unit)
                secondRelease.await()
            }
        }
        runCurrent()
        val rejected = assertFailsWith<BulkheadRejectedException> { bulkhead.execute { "third" } }
        assertFalse(rejected.timedOut)
        firstRelease.complete(Unit)
        first.join()
        secondStarted.await()
        secondRelease.complete(Unit)
        second.join()
        assertEquals("after", bulkhead.execute { "after" })
    }

    @Test
    fun waitTimeoutRejectsAndFreesTheQueueSlot() = runTest {
        val bulkhead = Bulkhead("db", maxConcurrent = 1, maxWaiting = 1, waitTimeout = 50.milliseconds)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            bulkhead.execute {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val rejected = assertFailsWith<BulkheadRejectedException> { bulkhead.execute { "waiting" } }
        assertTrue(rejected.timedOut)

        val waiter = async { bulkhead.execute { "waiter" } }
        runCurrent()
        assertFalse(waiter.isCompleted)
        release.complete(Unit)
        holder.join()
        assertEquals("waiter", waiter.await())
    }

    @Test
    fun cancelledWaiterDoesNotLeakQueueSlotOrPermit() = runTest {
        val bulkhead = Bulkhead("db", maxConcurrent = 1, maxWaiting = 1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            bulkhead.execute {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val waiter = launch { bulkhead.execute { } }
        runCurrent()
        waiter.cancelAndJoin()

        val next = async { bulkhead.execute { "next" } }
        runCurrent()
        assertFalse(next.isCompleted)
        release.complete(Unit)
        holder.join()
        assertEquals("next", next.await())
        assertEquals("after", bulkhead.execute { "after" })
    }

    @Test
    fun blockFailureReleasesPermit() = runTest {
        val bulkhead = Bulkhead("db", maxConcurrent = 1)
        assertFailsWith<IllegalStateException> { bulkhead.execute { error("boom") } }
        assertEquals("ok", bulkhead.execute { "ok" })
    }

    @Test
    fun registryIsolatesKeys() = runTest {
        val registry = BulkheadRegistry(maxConcurrent = 1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            registry.execute("a") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        assertFailsWith<BulkheadRejectedException> { registry.execute("a") { "full" } }
        assertEquals("b", registry.execute("b") { "b" })
        release.complete(Unit)
        holder.join()
    }

    @Test
    fun invalidConfigurationIsRejected() {
        assertFailsWith<IllegalArgumentException> { Bulkhead("db", maxConcurrent = 0) }
        assertFailsWith<IllegalArgumentException> { Bulkhead("db", maxConcurrent = 1, maxWaiting = -1) }
        assertFailsWith<IllegalArgumentException> {
            Bulkhead("db", maxConcurrent = 1, waitTimeout = 0.seconds)
        }
    }
}
