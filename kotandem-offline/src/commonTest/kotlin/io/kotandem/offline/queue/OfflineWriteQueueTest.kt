package io.kotandem.offline.queue

import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OfflineWriteQueueTest
 * Description: 验证离线写队列的持久化、顺序提交、结果分类、重试、冲突保留、取消安全、幂等键复用和账户隔离。
 */
class OfflineWriteQueueTest {
    @Test
    fun orderedFlushNeverOvertakesAnEarlierFailure() = runTest {
        val queue = newQueue(InMemoryLocalStore())
        val first = queue.enqueue("acc", "rename", "first", "key-1")
        queue.enqueue("acc", "rename", "second", "key-2")
        queue.flushInOrder("acc") { MutationResult.Retryable }
        assertEquals(listOf(1, 0), queue.all("acc").map { it.attempts })
        queue.flushInOrder("acc") { MutationResult.Conflict }
        queue.flushInOrder("acc") { error("blocked by conflict") }
        assertTrue(queue.discard("acc", first.id))
        queue.flushInOrder("acc") {
            assertEquals("second", it.payload)
            MutationResult.Applied
        }
        assertTrue(queue.all("acc").isEmpty())
    }

    @Test
    fun enqueuePersistsOriginalIntentAndDeduplicatesEquivalentKeys() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val first = queue.enqueue("acc", "create", "payload-1", "key-1")
        assertEquals("key-1", first.idempotencyKey)
        assertEquals("payload-1", first.payload)
        assertEquals(0, first.attempts)
        assertEquals(MutationState.PENDING, first.state)
        assertEquals(1L, first.sequence)
        assertEquals(1_000L, first.createdAt)

        val duplicate = queue.enqueue("acc", "create", "different-payload", "key-1")
        assertEquals(first, duplicate)
        assertEquals(listOf(first), queue.pending("acc"))

        val otherOperation = queue.enqueue("acc", "update", "payload-2", "key-1")
        assertNotEquals(first.id, otherOperation.id)
        assertEquals(2L, otherOperation.sequence)
        val otherAccount = queue.enqueue("other", "create", "payload-1", "key-1")
        assertNotEquals(first.id, otherAccount.id)
        assertEquals(1L, otherAccount.sequence)

        val reopened = newQueue(store, idPrefix = "unused")
        assertEquals(listOf(first, otherOperation), reopened.pending("acc"))
        assertEquals(listOf(otherAccount), reopened.pending("other"))
        assertEquals("key-1", reopened.pending("acc").first().idempotencyKey)
        assertEquals(listOf(first, otherOperation), reopened.all("acc"))

        val blankPayload = reopened.enqueue("acc", "blank-payload", "", "key-blank-payload")
        assertEquals("", blankPayload.payload)
        assertFailsWith<IllegalArgumentException> { queue.enqueue(" ", "op", "p", "k") }
        assertFailsWith<IllegalArgumentException> { queue.enqueue("acc", "", "p", "k") }
        assertFailsWith<IllegalArgumentException> { queue.enqueue("acc", "op", "p", " ") }
        assertFailsWith<IllegalArgumentException> { queue.pending(" ") }
    }

    @Test
    fun flushHandlesEveryResultOnceInFifoOrderAndPersistsStates() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val m1 = queue.enqueue("acc", "op-1", "p1", "key-1")
        val m2 = queue.enqueue("acc", "op-2", "p2", "key-2")
        val m3 = queue.enqueue("acc", "op-3", "p3", "key-3")
        val m4 = queue.enqueue("acc", "op-4", "p4", "key-4")
        val submitted = mutableListOf<OfflineMutation>()

        queue.flush("acc") { mutation ->
            submitted += mutation
            assertEquals(1, mutation.attempts)
            assertEquals(MutationState.PENDING, mutation.state)
            when (mutation.operation) {
                "op-1" -> MutationResult.Applied
                "op-2" -> MutationResult.Conflict
                "op-3" -> MutationResult.Retryable
                "op-4" -> MutationResult.Rejected
                else -> error("unexpected operation")
            }
        }
        assertEquals(listOf("key-1", "key-2", "key-3", "key-4"), submitted.map { it.idempotencyKey })
        assertTrue(queue.pending("acc").isEmpty())
        val conflict = queue.conflicts("acc").single()
        assertEquals(m2.id, conflict.id)
        assertEquals(1, conflict.attempts)
        assertEquals(MutationState.CONFLICT, conflict.state)
        val retrying = queue.retrying("acc").single()
        assertEquals(m3.id, retrying.id)
        assertEquals(1, retrying.attempts)
        assertEquals(MutationState.RETRY, retrying.state)
        val rejected = queue.rejected("acc").single()
        assertEquals(m4.id, rejected.id)
        assertEquals(1, rejected.attempts)
        assertEquals(MutationState.REJECTED, rejected.state)
        assertEquals(setOf(m2.id, m3.id, m4.id), queue.all("acc").map { it.id }.toSet())

        val reopened = newQueue(store, idPrefix = "later")
        val resumed = mutableListOf<String>()
        reopened.flush("acc") { mutation ->
            resumed += mutation.operation
            assertEquals("key-3", mutation.idempotencyKey)
            assertEquals(2, mutation.attempts)
            assertEquals(MutationState.PENDING, mutation.state)
            MutationResult.Applied
        }
        assertEquals(listOf("op-3"), resumed)
        assertTrue(reopened.retrying("acc").isEmpty())
        assertEquals(1, reopened.conflicts("acc").size)
        assertEquals(1, reopened.rejected("acc").size)
        assertTrue(reopened.pending("acc").isEmpty())

        var extraCalls = 0
        reopened.flush("acc") {
            extraCalls++
            MutationResult.Applied
        }
        assertEquals(0, extraCalls)
        assertTrue(reopened.conflicts("acc").single().attempts == 1)
        assertTrue(reopened.rejected("acc").single().attempts == 1)
    }

    @Test
    fun retryAndDiscardPreserveIntentExceptForExplicitStateChange() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val retryable = queue.enqueue("acc", "op-retry", "p-retry", "key-retry")
        val conflicted = queue.enqueue("acc", "op-conflict", "p-conflict", "key-conflict")
        queue.flush("acc") { mutation ->
            if (mutation.operation == "op-retry") MutationResult.Retryable else MutationResult.Conflict
        }

        val waiting = queue.retrying("acc").single()
        assertEquals(retryable.id, waiting.id)
        assertTrue(queue.retry("acc", waiting.id))
        val pending = queue.pending("acc").single()
        assertEquals(waiting.id, pending.id)
        assertEquals("key-retry", pending.idempotencyKey)
        assertEquals("p-retry", pending.payload)
        assertEquals(1, pending.attempts)
        assertEquals(MutationState.PENDING, pending.state)
        assertFalse(queue.retry("acc", pending.id))

        val conflict = queue.conflicts("acc").single()
        assertEquals(conflicted.id, conflict.id)
        assertTrue(queue.retry("acc", conflict.id))
        val requeued = queue.pending("acc").first { it.id == conflict.id }
        assertEquals("key-conflict", requeued.idempotencyKey)
        assertEquals(1, requeued.attempts)
        assertTrue(queue.conflicts("acc").isEmpty())

        assertTrue(queue.discard("acc", retryable.id))
        assertFalse(queue.discard("acc", retryable.id))
        assertFalse(queue.retry("acc", retryable.id))
        assertEquals(listOf(conflict.id), queue.all("acc").map { it.id })
        assertFalse(queue.discard("acc", "unknown"))
    }

    @Test
    fun conflictsStayUntilExplicitResolutionAndReapplyReusesOriginalKey() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val keep = queue.enqueue("acc", "op-keep", "local", "key-keep")
        queue.flush("acc") { MutationResult.Conflict }
        assertEquals(keep.id, queue.conflicts("acc").single().id)
        var calls = 0
        queue.flush("acc") {
            calls++
            MutationResult.Applied
        }
        assertEquals(0, calls)
        assertEquals(keep.id, queue.conflicts("acc").single().id)
        assertTrue(queue.resolveConflict("acc", keep.id, ConflictResolution.KEEP_SERVER))
        assertTrue(queue.conflicts("acc").isEmpty())
        assertFalse(queue.resolveConflict("acc", keep.id, ConflictResolution.KEEP_SERVER))

        val reapply = queue.enqueue("acc", "op-reapply", "original", "key-reapply")
        queue.flush("acc") { MutationResult.Conflict }
        assertEquals(1, queue.conflicts("acc").single().attempts)
        assertTrue(
            queue.resolveConflict("acc", reapply.id, ConflictResolution.REAPPLY, payload = "rebased"),
        )
        val pending = queue.pending("acc").single()
        assertEquals(reapply.id, pending.id)
        assertEquals("rebased", pending.payload)
        assertEquals("key-reapply", pending.idempotencyKey)
        assertEquals(1, pending.attempts)
        assertTrue(queue.conflicts("acc").isEmpty())
        assertFalse(queue.resolveConflict("acc", reapply.id, ConflictResolution.DISCARD))
        queue.flush("acc") { mutation ->
            assertEquals("rebased", mutation.payload)
            assertEquals("key-reapply", mutation.idempotencyKey)
            assertEquals(2, mutation.attempts)
            MutationResult.Applied
        }
        assertTrue(queue.all("acc").isEmpty())

        val discard = queue.enqueue("acc", "op-discard", "local", "key-discard")
        queue.flush("acc") { MutationResult.Conflict }
        assertTrue(queue.resolveConflict("acc", discard.id, ConflictResolution.DISCARD))
        assertTrue(queue.all("acc").isEmpty())
        assertFalse(queue.resolveConflict("acc", discard.id, ConflictResolution.KEEP_SERVER))
    }

    @Test
    fun cancellationDuringSubmitLeavesPendingWithOriginalKeyForRetry() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val original = queue.enqueue("acc", "op", "payload", "stable-key")
        val cancelled = assertFailsWith<CancellationException> {
            queue.flush("acc") { throw CancellationException("stop") }
        }
        assertEquals("stop", cancelled.message)

        val pending = queue.pending("acc").single()
        assertEquals(original.id, pending.id)
        assertEquals("stable-key", pending.idempotencyKey)
        assertEquals("payload", pending.payload)
        assertEquals(MutationState.PENDING, pending.state)
        assertEquals(1, pending.attempts)
        assertTrue(queue.retrying("acc").isEmpty())
        assertTrue(queue.conflicts("acc").isEmpty())

        val reopened = newQueue(store, idPrefix = "retry")
        var seenKey: String? = null
        reopened.flush("acc") { mutation ->
            seenKey = mutation.idempotencyKey
            assertEquals(2, mutation.attempts)
            assertEquals(MutationState.PENDING, mutation.state)
            MutationResult.Applied
        }
        assertEquals("stable-key", seenKey)
        assertTrue(reopened.all("acc").isEmpty())
    }

    @Test
    fun thrownSubmitErrorLeavesCurrentAttemptPendingAndStopsTheRound() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val first = queue.enqueue("acc", "op-1", "p1", "key-1")
        val second = queue.enqueue("acc", "op-2", "p2", "key-2")
        var calls = 0
        assertFailsWith<IllegalStateException> {
            queue.flush("acc") {
                calls++
                throw IllegalStateException("transport error")
            }
        }
        assertEquals(1, calls)
        val pending = queue.pending("acc")
        assertEquals(listOf(first.id, second.id), pending.map { it.id })
        assertEquals(1, pending[0].attempts)
        assertEquals(0, pending[1].attempts)
        assertEquals(MutationState.PENDING, pending[0].state)

        val attempts = mutableListOf<Int>()
        val keys = mutableListOf<String>()
        queue.flush("acc") { mutation ->
            attempts += mutation.attempts
            keys += mutation.idempotencyKey
            MutationResult.Applied
        }
        assertEquals(listOf(2, 1), attempts)
        assertEquals(listOf("key-1", "key-2"), keys)
        assertTrue(queue.all("acc").isEmpty())
    }

    @Test
    fun accountsIsolateFlushAndLocksWhileOtherAccountsCanProgress() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val first = queue.enqueue("a", "op", "p", "shared-key")
        val second = queue.enqueue("b", "op", "p", "shared-key")
        assertNotEquals(first.id, second.id)
        assertEquals(1L, first.sequence)
        assertEquals(1L, second.sequence)

        val processed = mutableListOf<String>()
        queue.flush("a") { mutation ->
            processed += mutation.account
            MutationResult.Applied
        }
        assertEquals(listOf("a"), processed)
        assertTrue(queue.pending("a").isEmpty())
        assertEquals(listOf(second), queue.pending("b"))
        assertFalse(queue.discard("a", second.id))
        assertFalse(queue.retry("a", second.id))

        val third = queue.enqueue("a", "op-a", "pa", "key-a")
        assertEquals(listOf(third), queue.all("a"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch {
            queue.flush("a") {
                started.complete(Unit)
                release.await()
                MutationResult.Applied
            }
        }
        started.await()
        withTimeout(1_000L) {
            queue.flush("b") { MutationResult.Applied }
        }
        assertTrue(queue.all("b").isEmpty())
        release.complete(Unit)
        job.join()
        assertTrue(queue.all("a").isEmpty())
    }

    @Test
    fun concurrentFlushCallsSubmitEachMutationOnlyOnce() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        queue.enqueue("acc", "op", "payload", "idempotent-key")
        var calls = 0
        coroutineScope {
            repeat(2) {
                launch {
                    queue.flush("acc") {
                        calls++
                        delay(5)
                        MutationResult.Applied
                    }
                }
            }
        }
        assertEquals(1, calls)
        assertTrue(queue.all("acc").isEmpty())
    }

    @Test
    fun corruptBinaryHeadCannotBeSkippedByBatchRead() = runTest {
        val store = InMemoryLocalStore()
        val queue = newQueue(store)
        val first = queue.enqueue("acc", "rename", "first", "key-first")
        queue.enqueue("acc", "rename", "second", "key-second")
        store.putBytes(queueNamespace("acc"), first.id, byteArrayOf(42))
        var submitted = false
        assertFailsWith<IllegalStateException> {
            queue.flushInOrder("acc") { submitted = true; MutationResult.Applied }
        }
        assertFalse(submitted)
        assertEquals(2, store.list(queueNamespace("acc")).size)
    }

    @Test
    fun readingLargeQueueUsesSingleBatchQueryAndClearRemovesAccountOnly() = runTest {
        val delegate = InMemoryLocalStore()
        var singleReads = 0
        var batchReads = 0
        val countingStore = object : LocalStore {
            override suspend fun getString(namespace: String, key: String): String? {
                singleReads++
                return delegate.getString(namespace, key)
            }

            override suspend fun putString(namespace: String, key: String, value: String) =
                delegate.putString(namespace, key, value)

            override suspend fun getBytes(namespace: String, key: String): ByteArray? =
                delegate.getBytes(namespace, key)

            override suspend fun putBytes(namespace: String, key: String, value: ByteArray) =
                delegate.putBytes(namespace, key, value)

            override suspend fun list(namespace: String, prefix: String): List<String> =
                delegate.list(namespace, prefix)

            override suspend fun delete(namespace: String, key: String): Boolean =
                delegate.delete(namespace, key)

            override suspend fun getAllStrings(namespace: String, prefix: String): Map<String, String> {
                batchReads++
                return delegate.getAllStrings(namespace, prefix)
            }

            override suspend fun deleteNamespace(namespace: String, prefix: String): Int =
                delegate.deleteNamespace(namespace, prefix)
        }
        val queue = newQueue(countingStore)
        repeat(60) { index ->
            queue.enqueue("acc", "rename", "name-$index", "key-$index")
        }
        queue.enqueue("other", "rename", "other-name", "key-0")
        singleReads = 0
        batchReads = 0

        val records = queue.all("acc")
        assertEquals(60, records.size)
        assertEquals(0, singleReads)
        assertEquals(1, batchReads)
        assertEquals(60, queue.clear("acc"))
        assertTrue(queue.all("acc").isEmpty())
        assertEquals(1, queue.all("other").size)
    }
}

private fun newQueue(
    store: LocalStore,
    idPrefix: String = "mutation",
    now: Long = 1_000L,
): OfflineWriteQueue {
    var sequence = 0
    return OfflineWriteQueue(
        store = store,
        clock = { now },
        idGenerator = { "$idPrefix-${++sequence}" },
    )
}
