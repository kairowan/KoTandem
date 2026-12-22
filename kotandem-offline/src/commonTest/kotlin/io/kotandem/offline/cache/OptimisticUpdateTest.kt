package io.kotandem.offline.cache

import io.kotandem.offline.store.InMemoryLocalStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OptimisticUpdateTest
 * Description: 验证乐观写入的提交、失败回滚、较新写入保护和过期前值处理。
 */
class OptimisticUpdateTest {
    @Test
    fun commitKeepsOptimisticValueAndClosesRollback() = runTest {
        val repository = repository()
        repository.writeThrough("acc", "key", "base", version = 3, ttlMillis = 500)
        val handle = repository.optimisticUpdate("acc", "key") { previous ->
            assertEquals("base", previous)
            "local"
        }
        assertEquals("base", handle.previous?.value)
        assertEquals("local", handle.value)
        val optimistic = repository.cached("acc", "key")
        assertNotNull(optimistic)
        assertEquals("local", optimistic.value)
        assertEquals(3L, optimistic.version)
        assertEquals(500L, optimistic.ttlMillis)
        assertEquals(1_000L, optimistic.writtenAt)

        assertTrue(handle.commit())
        assertFalse(handle.commit())
        assertFalse(handle.rollback())
        assertEquals("local", repository.cached("acc", "key")?.value)
    }

    @Test
    fun rollbackRestoresExactPreviousEntryAndCannotRepeat() = runTest {
        val store = InMemoryLocalStore()
        var now = 1_000L
        val repository = OfflineRepository(store, StringOfflineCodec, clock = { now })
        repository.writeThrough("acc", "key", "base", version = 4, ttlMillis = 300)
        now = 1_100L
        val handle = repository.optimisticUpdate("acc", "key") { "local" }
        now = 1_150L
        assertTrue(handle.rollback())
        val restored = repository.cached("acc", "key")
        assertNotNull(restored)
        assertEquals("base", restored.value)
        assertEquals(1_000L, restored.writtenAt)
        assertEquals(4L, restored.version)
        assertEquals(300L, restored.ttlMillis)
        assertFalse(handle.rollback())
        assertFalse(handle.commit())
    }

    @Test
    fun failedSubmissionRollsBackAndOptimisticCreationOrDeletionCanBeUndone() = runTest {
        val repository = repository()
        repository.writeThrough("acc", "key", "base", version = 2, ttlMillis = 200)
        val existing = repository.optimisticUpdate("acc", "key") { "pending" }
        val submission = runCatching {
            throw IllegalStateException("network failed")
        }
        assertTrue(submission.isFailure)
        assertTrue(existing.rollback())
        val restored = repository.cached("acc", "key")
        assertNotNull(restored)
        assertEquals("base", restored.value)
        assertEquals(2L, restored.version)

        var received: String? = "not-called"
        val created = repository.optimisticUpdate("acc", "new") { previous ->
            received = previous
            "pending-new"
        }
        assertNull(received)
        assertNull(created.previous)
        assertEquals("pending-new", repository.cached("acc", "new")?.value)
        assertTrue(created.rollback())
        assertNull(repository.cached("acc", "new"))

        val deleted = repository.optimisticUpdate("acc", "key") { null }
        assertNull(deleted.value)
        assertNull(repository.cached("acc", "key"))
        assertTrue(deleted.rollback())
        assertEquals("base", repository.cached("acc", "key")?.value)

        val committedDeletion = repository.optimisticUpdate("acc", "key") { null }
        assertTrue(committedDeletion.commit())
        assertNull(repository.cached("acc", "key"))
        assertFalse(committedDeletion.rollback())
    }

    @Test
    fun newerWriteAndConflictArePreservedWhenRollbackWouldClobberThem() = runTest {
        val store = InMemoryLocalStore()
        var now = 1_000L
        val repository = OfflineRepository(store, StringOfflineCodec, clock = { now })
        repository.writeThrough("acc", "key", "base")
        val handle = repository.optimisticUpdate("acc", "key") { "local" }
        now = 1_001L
        repository.writeThrough("acc", "key", "server-wins", version = 5)
        assertFalse(handle.rollback())
        val retained = repository.cached("acc", "key")
        assertNotNull(retained)
        assertEquals("server-wins", retained.value)
        assertEquals(5L, retained.version)
        assertFalse(handle.commit())
        assertFalse(handle.rollback())

        val second = repository.optimisticUpdate("acc", "key") { "second-local" }
        val independent = repository.optimisticUpdate("acc", "key") { "nested-local" }
        assertFalse(second.rollback())
        assertEquals("nested-local", repository.cached("acc", "key")?.value)
        assertTrue(independent.rollback())
        assertEquals("second-local", repository.cached("acc", "key")?.value)
    }

    @Test
    fun expiredPreviousIsDiscardedAndTransformFailureLeavesCacheIntact() = runTest {
        val store = InMemoryLocalStore()
        var now = 1_000L
        val repository = OfflineRepository(store, StringOfflineCodec, clock = { now })
        repository.writeThrough("acc", "expired", "old", version = 8, ttlMillis = 100)
        now = 1_100L
        val handle = repository.optimisticUpdate("acc", "expired") { previous ->
            assertNull(previous)
            "new"
        }
        assertNull(handle.previous)
        val entry = repository.cached("acc", "expired")
        assertNotNull(entry)
        assertEquals("new", entry.value)
        assertEquals(0L, entry.version)
        assertNull(entry.ttlMillis)
        assertTrue(handle.rollback())
        assertNull(repository.cached("acc", "expired"))

        repository.writeThrough("acc", "stable", "base")
        val before = repository.cached("acc", "stable")
        val failure = IllegalStateException("transform failed")
        assertFailsWith<IllegalStateException> {
            repository.optimisticUpdate("acc", "stable") { throw failure }
        }
        assertEquals(before, repository.cached("acc", "stable"))
    }
}

private fun repository(): OfflineRepository<String> =
    OfflineRepository(InMemoryLocalStore(), StringOfflineCodec, clock = { 1_000L })
