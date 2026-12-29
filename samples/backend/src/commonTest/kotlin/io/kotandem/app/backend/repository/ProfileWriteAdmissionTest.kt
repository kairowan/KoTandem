package io.kotandem.app.backend.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

/**
 * Project Name: KoTandem
 * Class Name: ProfileWriteAdmissionTest
 * Description: 验证同一用户写入限流不会阻塞其他用户，取消和异常都能归还名额。
 */
class ProfileWriteAdmissionTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun smallerPoolsLimitHotWritersAndLargerPoolsKeepTheCap() = runTest {
        for ((size, limit) in listOf(2 to 1, 3 to 2, 4 to 2, 5 to 3, 8 to 3, null to 3)) {
            val admission = ProfileWriteAdmission(size)
            val release = CompletableDeferred<Unit>()
            var entered = 0
            val writers = List(limit + 1) {
                async {
                    admission.execute("hot") {
                        entered++
                        release.await()
                    }
                }
            }
            runCurrent()
            assertEquals(limit, entered)
            assertEquals(1, admission.execute("other") { 1 })
            release.complete(Unit)
            writers.forEach { it.await() }
            assertEquals(limit + 1, entered)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun idleSlotRetainsItsLimitAfterAWaiterCancelsAndTheSubjectChanges() = runTest {
        val workers = StandardTestDispatcher(testScheduler)
        val admission = ProfileWriteAdmission(fixedPoolSize = 2, workers)
        for (subject in listOf("one", "two", "one")) {
            val release = CompletableDeferred<Unit>()
            val first = async {
                admission.execute(subject) {
                    assertSame(workers, currentCoroutineContext()[ContinuationInterceptor])
                    release.await()
                }
            }
            runCurrent()
            val waiting = async { admission.execute(subject) { error("unexpected grant") } }
            runCurrent()
            assertFalse(waiting.isCompleted)
            waiting.cancelAndJoin()
            release.complete(Unit)
            first.await()
            assertEquals(subject, admission.execute(subject) { subject })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onlySameSubjectQueuesAndWaitersCanLeave() = runTest {
        val admission = ProfileWriteAdmission(fixedPoolSize = 4)
        val release = CompletableDeferred<Unit>()
        val writers = List(2) { async { admission.execute("hot") { release.await() } } }
        runCurrent()
        val queued = async { admission.execute("hot") { 1 } }
        runCurrent()
        assertFalse(queued.isCompleted)
        assertEquals(2, admission.execute("cold") { 2 })
        queued.cancelAndJoin()
        val next = async { admission.execute("hot") { 3 } }
        runCurrent()
        assertFalse(next.isCompleted)
        writers.first().cancelAndJoin()
        assertEquals(3, next.await())
        assertFailsWith<IllegalStateException> { admission.execute("hot") { error("failed") } }
        assertEquals(4, admission.execute("hot") { 4 })
        release.complete(Unit)
        writers.drop(1).forEach { it.await() }
    }
}
