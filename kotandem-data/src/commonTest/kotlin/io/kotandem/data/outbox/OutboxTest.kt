package io.kotandem.data.outbox

import io.kotandem.data.transaction.SqlSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: OutboxTest
 * Description: 验证 Outbox 的租约围栏、续期、过期回收、退避重试、死信重投和消费端去重。
 */
class OutboxTest {
    private val session = object : SqlSession {
        override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()
    }

    private suspend fun enqueue(store: InMemoryOutboxStore, id: String = "m1", availableAtMillis: Long = 0) {
        store.enqueue(session, OutboxMessage(id, "user.changed", "payload", availableAtMillis = availableAtMillis))
    }

    @Test
    fun claimLeasesAreExclusiveAndExpiredClaimRotatesTheFence() = runTest {
        val store = InMemoryOutboxStore()
        enqueue(store)
        val first = store.claim(nowMillis = 0, leaseUntilMillis = 100, limit = 10).single()
        assertEquals("m1", first.message.id)
        assertEquals(1, first.version)
        assertTrue(store.claim(nowMillis = 50, leaseUntilMillis = 100, limit = 10).isEmpty())
        val competing = List(2) { async {
            store.claim(nowMillis = 100, leaseUntilMillis = 200, limit = 10)
        } }.awaitAll()
        val reclaimed = competing.flatten().single()
        assertEquals(1, competing.count { it.isNotEmpty() })
        assertNotEquals(first.leaseId, reclaimed.leaseId)
        assertEquals(first.version + 1, reclaimed.version)
        assertFalse(store.acknowledge(first, 100))
        assertFalse(store.reschedule(first, first.message.copy(attempts = 1, availableAtMillis = 100), 100))
        assertFalse(store.deadLetter(first, 100))
        assertNull(store.renew(first, 500, 100))
        assertTrue(store.claim(nowMillis = 150, leaseUntilMillis = 250, limit = 10).isEmpty())
        assertTrue(store.acknowledge(reclaimed, 150))
        assertTrue(store.claim(nowMillis = 200, leaseUntilMillis = 300, limit = 10).isEmpty())
    }

    @Test
    fun expiredLeaseCannotChangeStateBeforeReclaim() = runTest {
        val store = InMemoryOutboxStore()
        enqueue(store)
        val lease = store.claim(nowMillis = 0, leaseUntilMillis = 100, limit = 10).single()
        assertFalse(store.acknowledge(lease, 100))
        assertFalse(store.reschedule(lease, lease.message.copy(attempts = 1, availableAtMillis = 50), 100))
        assertFalse(store.deadLetter(lease, 100))
        assertNull(store.renew(lease, 200, 100))
        assertTrue(store.deadLetters().isEmpty())
        val reclaimed = store.claim(nowMillis = 100, leaseUntilMillis = 200, limit = 10).single()
        assertEquals(2, reclaimed.version)
        assertTrue(store.acknowledge(reclaimed, 150))
    }

    @Test
    fun renewRotatesTheLeaseAndOnlyTheReturnedLeaseRemainsValid() = runTest {
        val store = InMemoryOutboxStore()
        enqueue(store)
        val original = store.claim(nowMillis = 0, leaseUntilMillis = 100, limit = 10).single()
        assertNull(store.renew(original, 40, 50))
        val renewed = assertNotNull(store.renew(original, 300, 50))
        assertNotEquals(original.leaseId, renewed.leaseId)
        assertEquals(original.version + 1, renewed.version)
        assertEquals(300, renewed.leaseUntilMillis)
        assertFalse(store.acknowledge(original, 60))
        assertNull(store.renew(original, 400, 60))
        assertFalse(store.reschedule(original, original.message.copy(attempts = 1), 60))
        assertFalse(store.deadLetter(original, 60))
        assertTrue(store.claim(nowMillis = 150, leaseUntilMillis = 350, limit = 10).isEmpty())
        assertTrue(store.acknowledge(renewed, 250))
        assertTrue(store.claim(nowMillis = 300, leaseUntilMillis = 400, limit = 10).isEmpty())
    }

    @Test
    fun rescheduleDeadLetterAndRequeueRespectTheLeaseFence() = runTest {
        val store = InMemoryOutboxStore()
        enqueue(store)
        val lease = store.claim(nowMillis = 0, leaseUntilMillis = 100, limit = 10).single()
        assertFalse(store.reschedule(lease, OutboxMessage("other", "user.changed", "payload"), 5))
        assertTrue(store.reschedule(lease, lease.message.copy(attempts = 1, availableAtMillis = 50), 10))
        assertFalse(store.acknowledge(lease, 20))
        assertTrue(store.claim(nowMillis = 40, leaseUntilMillis = 140, limit = 10).isEmpty())
        val second = store.claim(nowMillis = 50, leaseUntilMillis = 150, limit = 10).single()
        assertEquals(1, second.message.attempts)
        assertEquals(50, second.message.availableAtMillis)
        assertEquals(lease.version + 2, second.version)
        assertFalse(store.reschedule(lease, lease.message.copy(attempts = 9, availableAtMillis = 50), 60))
        assertFalse(store.deadLetter(lease, 60))
        assertFalse(store.requeueDeadLetter("m1", 60))
        assertTrue(store.deadLetter(second, 60))
        val dead = store.deadLetters().single()
        assertEquals("m1", dead.id)
        assertEquals(2, dead.attempts)
        assertFalse(store.acknowledge(second, 61))
        assertFalse(store.deadLetter(second, 61))
        assertTrue(store.claim(nowMillis = 100, leaseUntilMillis = 200, limit = 10).isEmpty())
        assertTrue(store.requeueDeadLetter("m1", 200))
        assertFalse(store.requeueDeadLetter("m1", 200))
        assertTrue(store.deadLetters().isEmpty())
        val requeued = store.claim(nowMillis = 200, leaseUntilMillis = 300, limit = 10).single()
        assertEquals(0, requeued.message.attempts)
        assertTrue(requeued.version > second.version)
        assertNotEquals(second.leaseId, requeued.leaseId)
        assertFalse(store.acknowledge(second, 200))
        assertFalse(store.requeueDeadLetter("missing", 200))
        assertTrue(store.acknowledge(requeued, 250))
    }

    @Test
    fun inboxSkipsAlreadyProcessedMessageIds() = runTest {
        val inbox = InMemoryInbox()
        val message = OutboxMessage("m1", "user.changed", "payload")
        var handled = 0
        assertTrue(inbox.process(message) { handled++ })
        assertFalse(inbox.process(message) { handled++ })
        assertEquals(1, handled)
        val failing = OutboxMessage("m2", "user.changed", "payload")
        assertFailsWith<IllegalStateException> {
            inbox.process(failing) { error("handler failed") }
        }
        assertTrue(inbox.process(failing) { handled++ })
        assertEquals(2, handled)
        val concurrent = OutboxMessage("m3", "user.changed", "payload")
        val results = List(8) { async { inbox.process(concurrent) { handled++ } } }.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(3, handled)
    }

    @Test
    fun relayUsesInboxToSkipDuplicates() = runTest {
        var now = 0L
        val store = InMemoryOutboxStore()
        val inbox = InMemoryInbox()
        var dispatched = 0
        val relay = OutboxRelay(store, dispatch = { dispatched++ }, nowMillis = { now }, inbox = inbox)
        store.enqueue(session, OutboxMessage("m1", "user.changed", "payload"))
        assertEquals(OutboxDispatch(1, 1, 0), relay.dispatchOnce())
        store.enqueue(session, OutboxMessage("m1", "user.changed", "payload"))
        assertEquals(OutboxDispatch(1, 0, 0, duplicates = 1), relay.dispatchOnce())
        assertEquals(1, dispatched)
        assertTrue(store.claim(now + 1_000, now + 2_000, 10).isEmpty())
    }

    @Test
    fun lateAcknowledgmentFromAnExpiredLeaseDoesNotTouchTheReclaimedLease() = runTest {
        var now = 0L
        val store = InMemoryOutboxStore()
        enqueue(store)
        var reclaimed: OutboxLease? = null
        var calls = 0
        val relay = OutboxRelay(
            store,
            dispatch = {
                calls++
                now = 1_000
                reclaimed = store.claim(now, now + 100, 10).single()
            },
            leaseMillis = 100,
            nowMillis = { now },
        )
        val result = relay.dispatchOnce()
        assertEquals(OutboxDispatch(claimed = 1, delivered = 0, failed = 0, leaseLost = 1), result)
        assertEquals(1, calls)
        val current = assertNotNull(reclaimed)
        assertEquals(2, current.version)
        assertTrue(store.acknowledge(current, 1_000))
    }

    @Test
    fun relayRenewsLeaseWhileDispatchIsInFlight() = runTest {
        val store = InMemoryOutboxStore()
        enqueue(store)
        var dispatched = 0
        val scheduler = testScheduler
        val relay = OutboxRelay(
            store,
            dispatch = {
                dispatched++
                delay(250)
            },
            leaseMillis = 100,
            nowMillis = { scheduler.currentTime },
        )
        assertEquals(OutboxDispatch(1, 1, 0), relay.dispatchOnce())
        assertEquals(1, dispatched)
        assertTrue(store.claim(scheduler.currentTime + 1, scheduler.currentTime + 100, 10).isEmpty())
    }

    @Test
    fun failedDeliveryBacksOffThenDeadLettersWithoutDropping() = runTest {
        var now = 0L
        val store = InMemoryOutboxStore()
        store.enqueue(session, OutboxMessage("m1", "user.changed", "private-payload", availableAtMillis = 0))
        val relay = OutboxRelay(
            store,
            dispatch = { error("downstream unavailable") },
            leaseMillis = 100,
            retryBaseMillis = 10,
            retryMaxMillis = 40,
            maxAttempts = 3,
            nowMillis = { now },
        )
        assertEquals(OutboxDispatch(1, 0, 1), relay.dispatchOnce())
        assertTrue(store.claim(now + 1, now + 100, 10).isEmpty())
        now += 10
        assertEquals(OutboxDispatch(1, 0, 1), relay.dispatchOnce())
        now += 20
        assertEquals(OutboxDispatch(1, 0, 1), relay.dispatchOnce())
        assertEquals(3, store.deadLetters().single().attempts)
        assertEquals("m1", store.deadLetters().single().id)
    }

    @Test
    fun aTransientFailureIsRetriedAndSuccessIsAcknowledged() = runTest {
        var now = 0L
        var fail = true
        val delivered = mutableListOf<String>()
        val store = InMemoryOutboxStore()
        store.enqueue(session, OutboxMessage("m1", "user.changed", "value"))
        val relay = OutboxRelay(
            store,
            dispatch = {
                if (fail) error("retry")
                delivered.add(it.id)
            },
            nowMillis = { now },
        )
        assertEquals(1, relay.dispatchOnce().failed)
        fail = false
        now += 500
        assertEquals(1, relay.dispatchOnce().delivered)
        assertEquals(listOf("m1"), delivered)
        assertTrue(store.claim(now + 1_000, now + 2_000, 10).isEmpty())
    }
}
