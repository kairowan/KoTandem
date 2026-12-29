package io.kotandem.server.transport

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.Principal
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: ServerLimitsTest
 * Description: 验证请求准入的排队上限、统一期限、逐方法并发与每用户订阅额度。
 */
class ServerLimitsTest {
    @Test
    fun cancelledCallerCannotEnterWithoutDispatcherAndReleasesBothSlots() = runTest {
        val admission = RequestAdmission(
            ServerLimits(maxRequests = 1, maxPendingRequests = 0, requestConcurrency = mapOf("a" to 1)),
        )
        val deadline = Deadline.after(10.seconds, testScheduler.timeSource)
        var entered = false
        launch {
            checkNotNull(currentCoroutineContext()[Job]).cancel()
            admission.execute(deadline, "a") { entered = true }
        }.join()
        assertEquals(false, entered)
        assertEquals(42, admission.execute(deadline, "a") { 42 })
    }

    @Test
    fun admissionKeepsCallerJobWhenDispatcherAlreadyMatches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val admission = RequestAdmission(ServerLimits(requestDispatcher = dispatcher))
        val deadline = Deadline.after(10.seconds, testScheduler.timeSource)
        launch(dispatcher) {
            val caller = currentCoroutineContext()[Job]
            admission.execute(deadline, "same") {
                assertEquals(caller, currentCoroutineContext()[Job])
            }
        }.join()
    }

    @Test
    fun admittedWorkSharesDispatcherAndReleasesPermitsOnCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val admission = RequestAdmission(
            ServerLimits(
                maxRequests = 1,
                maxPendingRequests = 0,
                requestConcurrency = mapOf("a" to 1),
                requestDispatcher = dispatcher,
            ),
        )
        val deadline = Deadline.after(10.seconds, testScheduler.timeSource)
        suspend fun currentDispatcher() = currentCoroutineContext()[ContinuationInterceptor]
        val original = currentDispatcher()
        val entered = CompletableDeferred<Unit>()
        val first = launch {
            admission.execute(deadline, "a") {
                assertEquals<ContinuationInterceptor?>(dispatcher, currentDispatcher())
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        entered.await()
        first.cancelAndJoin()
        for (name in listOf("a", "b")) {
            val actual = admission.execute(deadline, name) { currentDispatcher() }
            assertEquals<ContinuationInterceptor?>(dispatcher, actual)
        }
        assertEquals(original, currentDispatcher())
    }

    @Test
    fun pendingQueueIsBoundedAndImmediateOverloadDoesNotWait() = runTest {
        val admission = RequestAdmission(
            ServerLimits(maxRequests = 1, maxPendingRequests = 1, queueTimeout = 10.seconds),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val second = async {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") { 2 }
        }
        runCurrent()
        val rejected = assertFailsWith<RpcFailure> {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") { 3 }
        }
        assertEquals(RpcError.OVERLOADED, rejected.error)
        release.complete(Unit)
        first.join()
        assertEquals(2, second.await())
    }

    @Test
    fun queueTimeoutAndUnifiedDeadlineKeepTheirOwnErrorCodes() = runTest {
        val slow = RequestAdmission(
            ServerLimits(
                maxRequests = 1, maxPendingRequests = 1, queueTimeout = 50.milliseconds,
                requestTimeout = 10.seconds,
            ),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            slow.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val queued = async {
            assertFailsWith<RpcFailure> {
                slow.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
            }
        }
        runCurrent()
        advanceTimeBy(51)
        assertEquals(RpcError.OVERLOADED, queued.await().error)
        release.complete(Unit)
        holder.join()

        val busy = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val hold = launch {
            slow.execute(Deadline.after(10.seconds, testScheduler.timeSource), "b") {
                busy.complete(Unit)
                finish.await()
            }
        }
        busy.await()
        val expired = async {
            assertFailsWith<RpcFailure> {
                slow.execute(Deadline.after(20.milliseconds, testScheduler.timeSource), "b") {}
            }
        }
        runCurrent()
        advanceTimeBy(21)
        assertEquals(RpcError.DEADLINE_EXCEEDED, expired.await().error)
        finish.complete(Unit)
        hold.join()
    }

    @Test
    fun routeConcurrencyIsEnforcedAfterGlobalAdmissionAndReleased() = runTest {
        val admission = RequestAdmission(
            ServerLimits(
                maxRequests = 2, maxPendingRequests = 1, queueTimeout = 100.milliseconds,
                requestConcurrency = mapOf("limited" to 1),
            ),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val second = async {
            assertFailsWith<RpcFailure> {
                admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") {}
            }
        }
        runCurrent()
        advanceTimeBy(101)
        assertEquals(RpcError.OVERLOADED, second.await().error)
        release.complete(Unit)
        first.join()
        assertEquals(
            42,
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") { 42 },
        )
    }

    @Test
    fun perUserAndGlobalSubscriptionLimitsAreReleased() = runTest {
        val admission = SubscriptionAdmission(
            ServerLimits(maxSubscriptions = 2, maxSubscriptionsPerUser = 1),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = launch {
            admission.execute(Principal("a")) {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val sameUser = assertFailsWith<RpcFailure> { admission.execute(Principal("a")) {} }
        assertEquals(RpcError.OVERLOADED, sameUser.error)
        val otherEntered = CompletableDeferred<Unit>()
        val otherRelease = CompletableDeferred<Unit>()
        val other = launch {
            admission.execute(Principal("b")) {
                otherEntered.complete(Unit)
                otherRelease.await()
            }
        }
        otherEntered.await()
        val globallyFull = assertFailsWith<RpcFailure> { admission.execute(Principal("c")) {} }
        assertEquals(RpcError.OVERLOADED, globallyFull.error)
        release.complete(Unit)
        first.join()
        otherRelease.complete(Unit)
        other.join()
        admission.execute(Principal("a")) {}
    }

    @Test
    fun cancelledRunningRequestReleasesGlobalAndRouteSlots() = runTest {
        val admission = RequestAdmission(
            ServerLimits(maxRequests = 1, maxPendingRequests = 0, requestConcurrency = mapOf("limited" to 1)),
        )
        val entered = CompletableDeferred<Unit>()
        val block = CompletableDeferred<Unit>()
        val holder = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") {
                entered.complete(Unit)
                block.await()
            }
        }
        entered.await()
        holder.cancelAndJoin()
        assertEquals(7, admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") { 7 })
    }

    @Test
    fun cancelledGlobalWaiterReleasesPendingSlot() = runTest {
        val admission = RequestAdmission(
            ServerLimits(maxRequests = 1, maxPendingRequests = 1, queueTimeout = 10.seconds),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val queued = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
        }
        runCurrent()
        val full = assertFailsWith<RpcFailure> {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
        }
        assertEquals(RpcError.OVERLOADED, full.error)
        queued.cancelAndJoin()
        runCurrent()

        val next = async {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") { 7 }
        }
        runCurrent()
        val refilled = assertFailsWith<RpcFailure> {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
        }
        assertEquals(RpcError.OVERLOADED, refilled.error)
        release.complete(Unit)
        holder.join()
        assertEquals(7, next.await())
        assertEquals(2, admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") { 2 })
    }

    @Test
    fun cancelledRouteWaiterReleasesGlobalSlot() = runTest {
        val admission = RequestAdmission(
            ServerLimits(
                maxRequests = 2, maxPendingRequests = 0, queueTimeout = 10.seconds,
                requestConcurrency = mapOf("limited" to 1),
            ),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val routeWaiter = async {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") {}
        }
        runCurrent()
        val full = assertFailsWith<RpcFailure> {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "other") {}
        }
        assertEquals(RpcError.OVERLOADED, full.error)
        routeWaiter.cancelAndJoin()
        runCurrent()
        assertEquals(3, admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "other") { 3 })
        release.complete(Unit)
        holder.join()
        assertEquals(5, admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "limited") { 5 })
    }

    @Test
    fun pendingCapacityIsRestoredAfterCancelledWaiters() = runTest {
        val admission = RequestAdmission(
            ServerLimits(maxRequests = 1, maxPendingRequests = 2, queueTimeout = 10.seconds),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val first = launch { admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {} }
        val second = launch { admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {} }
        runCurrent()
        assertEquals(
            RpcError.OVERLOADED,
            assertFailsWith<RpcFailure> {
                admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
            }.error,
        )
        first.cancelAndJoin()
        second.cancelAndJoin()
        runCurrent()
        val replacements = List(2) { index ->
            async { admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") { index } }
        }
        runCurrent()
        assertEquals(
            RpcError.OVERLOADED,
            assertFailsWith<RpcFailure> {
                admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
            }.error,
        )
        release.complete(Unit)
        holder.join()
        assertEquals(listOf(0, 1), replacements.awaitAll())
    }

    @Test
    fun timeoutAndReleaseAtTheSameDeadlineDoNotLeakSlots() = runTest {
        val admission = RequestAdmission(
            ServerLimits(maxRequests = 1, maxPendingRequests = 1, queueTimeout = 100.milliseconds),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val waiter = async {
            assertFailsWith<RpcFailure> {
                admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") {}
            }.error
        }
        runCurrent()
        advanceTimeBy(100)
        release.complete(Unit)
        runCurrent()
        assertEquals(RpcError.OVERLOADED, waiter.await())
        holder.join()
        assertEquals(1, admission.execute(Deadline.after(10.seconds, testScheduler.timeSource), "a") { 1 })
    }
}
