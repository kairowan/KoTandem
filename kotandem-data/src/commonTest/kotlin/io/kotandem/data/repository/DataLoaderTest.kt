package io.kotandem.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

/**
 * Project Name: KoTandem
 * Class Name: DataLoaderTest
 * Description: 验证按键批处理、去重、缓存、失败隔离、取消隔离、缺键、大小拆分与作用域收敛。
 */
class DataLoaderTest {
    @Test
    fun coalescesConcurrentDuplicateKeysAndCachesSuccessfulResults() = runTest {
        val batches = mutableListOf<List<Int>>()
        val loader = DataLoader<Int, Int>(scope = this) { keys ->
            batches.add(keys)
            keys.associateWith { it * 10 }
        }
        val pending = coroutineScope {
            (1..3).map { key -> async { loader.load(key) } } + async { loader.load(2) }
        }
        assertEquals(listOf(10, 20, 30), pending.take(3).awaitAll())
        assertEquals(20, pending[3].await())
        assertEquals(listOf(listOf(1, 2, 3)), batches)

        assertEquals(20, loader.load(2))
        assertEquals(listOf(30, 10, 30), loader.loadMany(listOf(3, 1, 3)))
        assertEquals(listOf(listOf(1, 2, 3)), batches)
    }

    @Test
    fun disabledCacheStillDeduplicatesInflightKeys() = runTest {
        val batches = mutableListOf<List<Int>>()
        val loader = DataLoader<Int, Int>(scope = this, cache = false) { keys ->
            batches.add(keys)
            keys.associateWith { it }
        }
        val pending = coroutineScope {
            listOf(async { loader.load(1) }, async { loader.load(1) })
        }
        assertEquals(listOf(1, 1), pending.awaitAll())
        assertEquals(listOf(listOf(1)), batches)

        assertEquals(1, loader.load(1))
        assertEquals(listOf(1), batches[1])
        assertEquals(5, loader.loadMany(listOf(5, 5)).first())
        assertEquals(listOf(listOf(1), listOf(1), listOf(5)), batches)
    }

    @Test
    fun splitsBatchesAtTheLimitAndPreservesLoadManyOrder() = runTest {
        val batches = mutableListOf<List<Int>>()
        val loader = DataLoader<Int, Int>(scope = this, maxBatchSize = 2, cache = false) { keys ->
            batches.add(keys)
            keys.associateWith { it * 2 }
        }
        assertEquals(listOf(2, 4, 6, 8, 10), loader.loadMany(listOf(1, 2, 3, 4, 5)))
        assertEquals(listOf(listOf(1, 2), listOf(3, 4), listOf(5)), batches)
        assertEquals(emptyList(), loader.loadMany(emptyList()))
        assertEquals(3, batches.size)
    }

    @Test
    fun propagatesLoaderFailureToEveryBatchMemberWithoutCachingIt() = runTest {
        val failure = IllegalStateException("batch failed")
        var calls = 0
        val loader = DataLoader<Int, Int>(scope = this) { keys ->
            calls++
            if (calls == 1) throw failure else keys.associateWith { it }
        }
        val outcomes = coroutineScope {
            (1..2).map { key -> async { runCatching { loader.load(key) } } }.awaitAll()
        }
        outcomes.forEach {
            val thrown = it.exceptionOrNull()
            assertIs<IllegalStateException>(thrown)
            assertEquals("batch failed", thrown.message)
        }
        assertEquals(1, calls)
        assertEquals(1, loader.load(1))
        assertEquals(2, loader.load(2))
        assertEquals(3, calls)
    }

    @Test
    fun missingKeysFailIndividuallyWhileUnexpectedKeysFailTheWholeBatch() = runTest {
        var calls = 0
        val loader = DataLoader<Int, Int>(scope = this, cache = false) { keys ->
            calls++
            if (calls == 1) keys.filter { it != 2 }.associateWith { it * 10 }
            else mapOf(1 to 1, 99 to 99)
        }
        val first = coroutineScope {
            (1..3).map { key -> async { runCatching { loader.load(key) } } }.awaitAll()
        }
        assertEquals(10, first[0].getOrThrow())
        assertFailsWith<DataLoaderException> { first[1].getOrThrow() }
        assertEquals(30, first[2].getOrThrow())

        val second = coroutineScope {
            listOf(1, 2).map { key -> async { runCatching { loader.load(key) } } }.awaitAll()
        }
        second.forEach { assertFailsWith<DataLoaderException> { it.getOrThrow() } }
        assertEquals(2, calls)
    }

    @Test
    fun cancellingOneCallerDoesNotCancelTheSharedBatchOrOtherCallers() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val loader = DataLoader<Int, Int>(scope = this) { keys ->
            calls++
            started.complete(Unit)
            release.await()
            keys.associateWith { it * 2 }
        }
        val second = async { loader.load(2) }
        val first = async { loader.load(1) }
        started.await()
        first.cancelAndJoin()
        release.complete(Unit)
        assertEquals(4, second.await())
        assertEquals(1, calls)
    }

    @Test
    fun scopeCancellationFailsPendingCallsAndLeavesNoChildCoroutines() = runTest {
        val job = Job()
        val scope = CoroutineScope(coroutineContext + job)
        val loader = DataLoader<Int, Int>(scope = scope) { keys -> keys.associateWith { it } }
        assertEquals(1, loader.load(1))
        yield()
        assertTrue(job.children.toList().isEmpty())

        val started = CompletableDeferred<Unit>()
        val stuck = DataLoader<Int, Int>(scope = scope) {
            started.complete(Unit)
            awaitCancellation()
        }
        val pending = async { runCatching { stuck.load(4) } }
        started.await()
        job.cancel()
        val outcome = pending.await()
        assertTrue(outcome.isFailure)
        assertIs<CancellationException>(outcome.exceptionOrNull())
    }
}
