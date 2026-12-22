package io.kotandem.cache.policy

import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.cache.store.CacheWrite
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: CacheTest
 * Description: 验证两层缓存的 TTL、空值、批量、失效、降级、观察器和请求期限行为。
 */
class CacheTest {
    private fun cache(
        clock: TestTimeSource,
        store: MemoryCacheStore? = null,
        observer: CacheObserver = CacheObserver.None,
        policy: CachePolicy = CachePolicy(ttlSeconds = 60, localEntries = 8, jitter = TtlJitter.none),
        wallClock: CacheWallClock = CacheWallClock.System,
        invalidation: CacheInvalidationPublisher? = null,
    ): Cache<String> = Cache(policy, StringCodec, store, clock, observer, wallClock, invalidation)

    @Test
    fun lruCapacityAndTtlExpiryApplyToLocalLayer() = runTest {
        val clock = TestTimeSource()
        val cache = cache(clock, policy = CachePolicy(10, localEntries = 2, jitter = TtlJitter.none))
        cache.put("a", "A")
        clock += 5.seconds
        cache.put("b", "B")
        assertEquals("A", cache.get("a"))
        cache.put("c", "C")
        assertNull(cache.get("b"))
        assertEquals("A", cache.get("a"))
        assertEquals("C", cache.get("c"))
        clock += 11.seconds
        assertNull(cache.get("a"))
        assertNull(cache.get("c"))
    }

    @Test
    fun jitterIsAppliedToPositiveAndNegativeWrites() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val observer = RecordingObserver()
        val jitter = TtlJitter { ttlSeconds -> ttlSeconds + 5 }
        val policy = CachePolicy(10, negativeTtlSeconds = 3, localEntries = 8, jitter = jitter)
        val cache = Cache(policy, StringCodec, store, clock, observer)
        assertEquals("value", cache.getOrLoad("value") { "value" })
        assertEquals(15, store.ttls["value"])
        assertNull(cache.getOrLoad("missing") { null })
        assertEquals(8, store.ttls["missing"])
        clock += 14.seconds
        assertEquals("value", cache.get("value"))
        clock += 2.seconds
        assertNull(cache.get("value"))
        assertNull(cache.get("missing"))
        assertEquals(2, observer.loads.size)
        assertTrue(observer.loads.all { it >= Duration.ZERO })
    }

    @Test
    fun nullLoaderResultsAreCachedInBothLayers() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val policy = CachePolicy(60, negativeTtlSeconds = 30, localEntries = 8, jitter = TtlJitter.none)
        val first = Cache(policy, StringCodec, store, clock)
        var loads = 0
        assertNull(first.getOrLoad("missing") { loads++; null })
        assertEquals(1, loads)
        assertNotNull(store.values["missing"])
        assertNull(first.getOrLoad("missing") { loads++; "unexpected" })
        assertEquals(1, loads)
        val second = Cache(policy, StringCodec, store, clock)
        assertNull(second.getOrLoad("missing") { loads++; "unexpected" })
        assertEquals(1, loads)
        assertTrue(second.getAll(listOf("missing")).containsKey("missing"))
    }

    @Test
    fun observationsReportHitSourcesLoadDurationAndDegradation() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val observer = RecordingObserver()
        val policy = CachePolicy(60, localEntries = 8, jitter = TtlJitter.none)
        val cache = Cache(policy, StringCodec, store, clock, observer)
        assertEquals("value", cache.getOrLoad("k") {
            clock += 2.seconds
            "value"
        })
        assertEquals(listOf(CacheHitSource.LOADER), observer.hits)
        assertEquals(listOf(2.seconds), observer.loads)
        assertEquals("value", cache.get("k"))
        assertEquals(1, observer.hits.count { it == CacheHitSource.L1 })
        val reader = Cache(policy, StringCodec, store, clock, observer)
        assertEquals("value", reader.get("k"))
        assertEquals(1, observer.hits.count { it == CacheHitSource.L2 })
        assertEquals("value", reader.get("k"))
        assertEquals(2, observer.hits.count { it == CacheHitSource.L1 })

        store.failGet = true
        val other = Cache(policy, StringCodec, store, clock, observer)
        assertEquals("fallback", other.getOrLoad("other") { "fallback" })
        assertEquals(1, observer.degraded)
    }

    @Test
    fun batchReadUsesSingleL2CallAndKeepsNullEntries() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val policy = CachePolicy(60, localEntries = 8, jitter = TtlJitter.none)
        val writer = Cache(policy, StringCodec, store, clock)
        writer.put("a", "A")
        writer.put("b", "B")
        writer.put("empty", null)
        store.getCalls = 0
        store.getAllCalls = 0
        val reader = Cache(policy, StringCodec, store, clock)
        val found = reader.getAll(listOf("a", "b", "missing", "empty"))
        assertEquals(setOf("a", "b", "empty"), found.keys)
        assertEquals("A", found["a"])
        assertEquals("B", found["b"])
        assertTrue(found.containsKey("empty"))
        assertNull(found["empty"])
        assertEquals(1, store.getAllCalls)
        assertEquals(0, store.getCalls)
        reader.getAll(listOf("a", "b"))
        assertEquals(1, store.getAllCalls)
    }

    @Test
    fun batchWriteAndInvalidationUseStoreBatchEntry() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store)
        cache.putAll(mapOf("a" to "A", "b" to "B", "empty" to null))
        assertEquals(1, store.applyCalls)
        assertEquals("A", cache.get("a"))
        assertEquals("B", cache.get("b"))
        assertTrue(store.values.containsKey("empty"))
        cache.invalidateAll(listOf("a", "b"))
        assertEquals(2, store.applyCalls)
        assertNull(cache.get("a"))
        assertNull(cache.get("b"))
    }

    @Test
    fun invalidationRemovesBothLayersAndRejectsStaleInFlightFill() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store)
        cache.put("k", "old")
        cache.invalidate("k")
        assertNull(cache.get("k"))
        assertNull(store.values["k"])

        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        val oldCall = async {
            cache.getOrLoad("race") {
                loads++
                started.complete(Unit)
                gate.await()
                "old"
            }
        }
        started.await()
        cache.invalidate("race")
        val newCall = async {
            cache.getOrLoad("race") {
                loads++
                "new"
            }
        }
        assertEquals("new", newCall.await())
        gate.complete(Unit)
        assertEquals("old", oldCall.await())
        assertEquals("new", cache.get("race"))
        assertEquals(2, loads)
    }

    @Test
    fun singleFlightCoalescesSameKeyAndCancellingWaiterKeepsLeader() = runTest {
        val clock = TestTimeSource()
        val observer = RecordingObserver()
        val cache = cache(clock, observer = observer)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        val calls = List(4) {
            async {
                cache.getOrLoad("key") {
                    loads++
                    started.complete(Unit)
                    gate.await()
                    "value"
                }
            }
        }
        started.await()
        while (observer.merged < calls.size - 1) yield()
        gate.complete(Unit)
        assertEquals(List(4) { "value" }, calls.awaitAll())
        assertEquals(1, loads)
        assertEquals(3, observer.merged)

        val secondStarted = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val leader = async {
            cache.getOrLoad("next") {
                loads++
                secondStarted.complete(Unit)
                secondGate.await()
                "next"
            }
        }
        secondStarted.await()
        val waiter = async { cache.getOrLoad("next") { "unreachable" } }
        while (observer.merged < 4) yield()
        waiter.cancelAndJoin()
        secondGate.complete(Unit)
        assertEquals("next", leader.await())
        assertEquals(2, loads)
    }

    @Test
    fun cancellingLeaderLetsWaitingCallerRetryWithoutStaleCache() = runTest {
        val clock = TestTimeSource()
        val observer = RecordingObserver()
        val cache = cache(clock, observer = observer)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        val leader = launch {
            cache.getOrLoad("key") {
                loads++
                started.complete(Unit)
                gate.await()
                "old"
            }
        }
        started.await()
        val waiter = async {
            cache.getOrLoad("key") {
                loads++
                "new"
            }
        }
        while (observer.merged < 1) yield()
        leader.cancelAndJoin()
        assertEquals("new", waiter.await())
        assertEquals(2, loads)
        assertEquals("new", cache.get("key"))
    }

    @Test
    fun degradedStoreFallsBackToLoaderAndCounts() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val observer = RecordingObserver()
        val cache = cache(clock, store, observer)
        store.failGet = true
        assertEquals("value", cache.getOrLoad("k") { "value" })
        assertEquals(1, observer.degraded)
        assertEquals("value", cache.get("k"))
        assertEquals(1, observer.degraded)
        store.failGet = false
        store.failPut = true
        assertEquals("next", cache.getOrLoad("other") { "next" })
        assertEquals(2, observer.degraded)
        store.failPut = false
        store.put("corrupt", byteArrayOf(9), 60)
        assertEquals("fixed", cache.getOrLoad("corrupt") { "fixed" })
        assertEquals(3, observer.degraded)
        val reader = cache(clock, store, observer)
        store.failGetAll = true
        assertTrue(reader.getAll(listOf("k", "other")).isEmpty())
        assertEquals(4, observer.degraded)
        store.failGetAll = false
        store.failRemove = true
        assertFailsWith<CacheUnavailable> { cache.invalidate("k") }
        assertEquals(5, observer.degraded)
    }

    @Test
    fun storeDefaultBatchMethodsDelegateInOrder() = runTest {
        val store = DefaultBatchStore()
        val cache = Cache(
            CachePolicy(ttlSeconds = 60, localEntries = 4, jitter = TtlJitter.none),
            StringCodec,
            store,
        )
        assertTrue(cache.getAll(listOf("a", "b")).isEmpty())
        assertEquals(listOf("get:a", "get:b"), store.operations)
        store.operations.clear()
        cache.putAll(mapOf("a" to "A"))
        assertEquals(listOf("put:a:60"), store.operations)
        store.operations.clear()
        cache.invalidateAll(listOf("a"))
        assertEquals(listOf("remove:a"), store.operations)
    }

    @Test
    fun afterCommitRegistersWithoutInvalidatingUntilDriven() = runTest {
        val clock = TestTimeSource()
        val cache = cache(clock)
        cache.put("k", "value")
        val pending = mutableListOf<suspend () -> Unit>()
        cache.afterCommit("k", AfterCommit { pending += it })
        assertEquals(1, pending.size)
        assertEquals("value", cache.get("k"))
        pending.single().invoke()
        assertNull(cache.get("k"))
    }

    @Test
    fun requestDeadlineStopsLoaderWithoutCaching() = runTest {
        val clock = TestTimeSource()
        val cache = cache(clock)
        val context = RequestContext(
            requestId = "request-1",
            traceId = "trace-1",
            procedure = "test",
            deadline = Deadline.after(50.milliseconds),
        )
        assertFailsWith<TimeoutCancellationException> {
            withRequestContext(context) {
                cache.getOrLoad("key") {
                    delay(5.seconds)
                    "value"
                }
            }
        }
        assertNull(cache.get("key"))
    }

    @Test
    fun expiredRequestDeadlineTimesOutBeforeLoader() = runTest {
        val clock = TestTimeSource()
        val cache = cache(clock)
        val deadline = Deadline.after(50.milliseconds, clock)
        var loads = 0
        clock += 100.milliseconds
        val context = RequestContext(
            requestId = "request-2",
            traceId = "trace-2",
            procedure = "test",
            deadline = deadline,
        )
        assertFailsWith<TimeoutCancellationException> {
            withRequestContext(context) {
                cache.getOrLoad("key") {
                    loads++
                    "value"
                }
            }
        }
        assertEquals(0, loads)
    }

    @Test
    fun jitterBoundsAndIdentity() {
        val jitter = TtlJitter.spread(0.5, Random(7))
        repeat(64) { value -> assertTrue(jitter.apply(10) in 10..15, "value $value") }
        assertEquals(20, TtlJitter.none.apply(20))
        assertFalse(TtlJitter.spread(0.0, Random(1)).apply(10) != 10)
    }
    @Test
    fun invalidationBlocksLookupUntilL2RemovalFinishesWithoutStaleBackfill() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        cache.put("k", "old")
        val removeStarted = CompletableDeferred<Unit>()
        val releaseRemove = CompletableDeferred<Unit>()
        store.beforeRemove = { key ->
            if (key == "k") {
                removeStarted.complete(Unit)
                releaseRemove.await()
            }
        }
        val invalidating = async { cache.invalidate("k") }
        removeStarted.await()
        val read = async { cache.get("k") }
        repeat(8) { yield() }
        assertFalse(read.isCompleted)
        releaseRemove.complete(Unit)
        invalidating.await()
        assertNull(read.await())
        assertNull(cache.get("k"))
        assertNull(store.values["k"])
    }

    @Test
    fun batchLookupWaitsForInvalidationBeforeReadingL2() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        cache.put("a", "A")
        cache.put("b", "B")
        val removeStarted = CompletableDeferred<Unit>()
        val releaseRemove = CompletableDeferred<Unit>()
        store.beforeRemove = { key ->
            if (key == "a") {
                removeStarted.complete(Unit)
                releaseRemove.await()
            }
        }
        val invalidating = async { cache.invalidate("a") }
        removeStarted.await()
        val all = async { cache.getAll(listOf("a", "b")) }
        repeat(8) { yield() }
        assertFalse(all.isCompleted)
        releaseRemove.complete(Unit)
        invalidating.await()
        val found = all.await()
        assertEquals(setOf("b"), found.keys)
        assertEquals("B", found["b"])
        assertNull(cache.get("a"))
    }

    @Test
    fun differentKeysUseIndependentInvalidationVersions() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        cache.put("other", "OTHER")
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val loaded = async {
            cache.getOrLoad("a") {
                started.complete(Unit)
                gate.await()
                "A"
            }
        }
        started.await()
        cache.invalidate("other")
        assertNull(cache.get("other"))
        assertNull(store.values["other"])
        gate.complete(Unit)
        assertEquals("A", loaded.await())
        assertEquals("A", cache.get("a"))
        assertNotNull(store.values["a"])
        cache.put("b", "B")
        cache.invalidate("a")
        assertEquals("B", cache.get("b"))
    }

    @Test
    fun invalidationDuringLoaderDoesNotWriteBackOldResult() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val oldCall = async {
            cache.getOrLoad("k") {
                started.complete(Unit)
                gate.await()
                "loaded-old"
            }
        }
        started.await()
        cache.invalidate("k")
        gate.complete(Unit)
        assertEquals("loaded-old", oldCall.await())
        assertNull(cache.get("k"))
        assertNull(store.values["k"])
    }

    @Test
    fun waiterOfInvalidatedLoadRetriesInsteadOfReturningStaleValue() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val observer = RecordingObserver()
        val cache = cache(clock, store, observer, wallClock = wall)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val oldCall = async {
            cache.getOrLoad("k") {
                started.complete(Unit)
                gate.await()
                "old"
            }
        }
        started.await()
        val waiter = async { cache.getOrLoad("k") { "new" } }
        while (observer.merged < 1) yield()
        cache.invalidate("k")
        val newCall = async { cache.getOrLoad("k") { "new" } }
        assertEquals("new", newCall.await())
        gate.complete(Unit)
        assertEquals("old", oldCall.await())
        assertEquals("new", waiter.await())
        assertEquals("new", cache.get("k"))
        val reader = cache(clock, store, wallClock = wall)
        assertEquals("new", reader.get("k"))
    }

    @Test
    fun l2BackfillInheritsRemainingTtlWithoutReapplyingJitter() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock(5_000_000L)
        val jitterCalls = mutableListOf<Int>()
        val policy = CachePolicy(
            ttlSeconds = 60,
            negativeTtlSeconds = 30,
            localEntries = 8,
            jitter = TtlJitter { ttlSeconds ->
                jitterCalls += ttlSeconds
                ttlSeconds
            },
        )
        val store = MemoryCacheStore(clock)
        val writer = Cache(policy, StringCodec, store, clock, wallClock = wall)
        writer.put("k", "v")
        assertEquals(listOf(60), jitterCalls)
        assertEquals(60, store.ttls["k"])
        clock += 45.seconds
        wall.nowMillis += 45_000L
        val observer = RecordingObserver()
        val reader = Cache(policy, StringCodec, store, clock, observer, wallClock = wall)
        assertEquals("v", reader.get("k"))
        assertEquals(listOf(60), jitterCalls)
        assertEquals(listOf(CacheHitSource.L2), observer.hits)
        clock += 14.seconds
        wall.nowMillis += 14_000L
        assertEquals("v", reader.get("k"))
        assertEquals(listOf(CacheHitSource.L2, CacheHitSource.L1), observer.hits)
        assertEquals(listOf(60), jitterCalls)
        clock += 2.seconds
        wall.nowMillis += 2_000L
        assertNull(reader.get("k"))
    }

    @Test
    fun expiredEncodedEntryIsMissAndCleanedFromL2() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock(1_000_000L)
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        cache.put("k", "v")
        cache.put("b", "B")
        wall.nowMillis += 61_000L
        val reader = cache(clock, store, wallClock = wall)
        assertNull(reader.get("k"))
        assertFalse(store.values.containsKey("k"))
        assertTrue(reader.getAll(listOf("b")).isEmpty())
        assertFalse(store.values.containsKey("b"))
    }

    @Test
    fun legacyEntryFormatRemainsReadableWithoutRejitter() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock(1_000_000L)
        val store = MemoryCacheStore(clock)
        var jitterCalls = 0
        val policy = CachePolicy(
            ttlSeconds = 30,
            negativeTtlSeconds = 10,
            localEntries = 8,
            jitter = TtlJitter { ttlSeconds ->
                jitterCalls++
                ttlSeconds
            },
        )
        val cache = Cache(policy, StringCodec, store, clock, wallClock = wall)
        store.put("legacy", byteArrayOf(1) + "old-format".encodeToByteArray(), 30)
        store.put("legacy-null", byteArrayOf(0), 10)
        assertEquals("old-format", cache.get("legacy"))
        assertTrue(cache.getAll(listOf("legacy-null")).containsKey("legacy-null"))
        assertEquals(0, jitterCalls)
        assertEquals("old-format", cache.get("legacy"))
        clock += 29.seconds
        assertEquals("old-format", cache.get("legacy"))
        clock += 2.seconds
        assertNull(cache.get("legacy"))
    }

    @Test
    fun inMemoryBusInvalidatesRemoteL1AndRemoteInFlightLoader() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val policy = CachePolicy(ttlSeconds = 60, localEntries = 8, jitter = TtlJitter.none)
        val bus = InMemoryCacheInvalidationBus()
        val local = Cache(policy, StringCodec, store, clock, wallClock = wall, invalidation = bus)
        val remote = Cache(policy, StringCodec, store, clock, wallClock = wall)
        val subscription = bus.bindRemoteInvalidations(remote)
        try {
            local.put("k", "old")
            assertEquals("old", remote.get("k"))
            local.invalidate("k")
            store.failGet = true
            assertNull(remote.get("k"))
            store.failGet = false

            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val loading = async {
                remote.getOrLoad("r") {
                    started.complete(Unit)
                    gate.await()
                    "loaded"
                }
            }
            started.await()
            local.invalidate("r")
            gate.complete(Unit)
            assertEquals("loaded", loading.await())
            assertNull(remote.get("r"))
            assertNull(store.values["r"])
        } finally {
            subscription.close()
        }
    }

    @Test
    fun localInvalidationOnlyClearsL1AndClosedSubscriptionStopsNotifications() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val policy = CachePolicy(ttlSeconds = 60, localEntries = 8, jitter = TtlJitter.none)
        val bus = InMemoryCacheInvalidationBus()
        val local = Cache(policy, StringCodec, store, clock, wallClock = wall, invalidation = bus)
        val remote = Cache(policy, StringCodec, store, clock, wallClock = wall)
        val subscription = bus.bindRemoteInvalidations(remote)
        local.put("k", "v")
        assertEquals("v", remote.get("k"))
        remote.invalidateLocal(listOf("k"))
        assertNotNull(store.values["k"])
        assertEquals("v", remote.get("k"))
        subscription.close()
        local.invalidate("k")
        assertEquals("v", remote.get("k"))
    }

    @Test
    fun getOrLoadWaitsForInvalidationBeforeReadingL2AndNeverReturnsOldValue() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        cache.put("k", "old")
        val removeStarted = CompletableDeferred<Unit>()
        val releaseRemove = CompletableDeferred<Unit>()
        store.beforeRemove = { key ->
            if (key == "k") {
                removeStarted.complete(Unit)
                releaseRemove.await()
            }
        }
        val invalidating = async { cache.invalidate("k") }
        removeStarted.await()
        var loads = 0
        val loading = async {
            cache.getOrLoad("k") {
                loads++
                "fresh"
            }
        }
        repeat(8) { yield() }
        assertFalse(loading.isCompleted)
        assertEquals(0, loads)
        releaseRemove.complete(Unit)
        invalidating.await()
        assertEquals("fresh", loading.await())
        assertEquals(1, loads)
        assertEquals("fresh", cache.get("k"))
    }

    @Test
    fun batchInvalidationWaitsForL2DeleteBeforeLookupAndGetAll() = runTest {
        val clock = TestTimeSource()
        val wall = TestWallClock()
        val store = MemoryCacheStore(clock)
        val cache = cache(clock, store, wallClock = wall)
        cache.put("a", "A")
        cache.put("b", "B")
        val deleteStarted = CompletableDeferred<Unit>()
        val releaseDelete = CompletableDeferred<Unit>()
        store.beforeApplyAll = { writes ->
            if (writes.any { it is CacheWrite.Remove }) {
                deleteStarted.complete(Unit)
                releaseDelete.await()
            }
        }
        val invalidating = async { cache.invalidateAll(listOf("a", "b")) }
        deleteStarted.await()
        val all = async { cache.getAll(listOf("a", "b")) }
        val one = async { cache.get("a") }
        repeat(8) { yield() }
        assertFalse(all.isCompleted)
        assertFalse(one.isCompleted)
        releaseDelete.complete(Unit)
        invalidating.await()
        assertTrue(all.await().isEmpty())
        assertNull(one.await())
    }

    @Test
    fun failedLoadPropagatesToWaitersWithoutRepeatingLoader() = runTest {
        val clock = TestTimeSource()
        val observer = RecordingObserver()
        val cache = cache(clock, observer = observer)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val leader = async {
            runCatching {
                cache.getOrLoad("k") {
                    started.complete(Unit)
                    gate.await()
                    throw IllegalStateException("boom")
                }
            }
        }
        started.await()
        val waiter = async {
            runCatching { cache.getOrLoad("k") { "unexpected" } }
        }
        while (observer.merged < 1) yield()
        gate.complete(Unit)
        val leaderResult = leader.await()
        val waiterResult = waiter.await()
        assertTrue(leaderResult.isFailure)
        assertTrue(waiterResult.isFailure)
        assertEquals("boom", waiterResult.exceptionOrNull()?.message)
        assertEquals(1, observer.loads.size)
    }

}
