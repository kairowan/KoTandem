package io.kotandem.offline.sync

import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OfflineSyncTest
 * Description: 验证同步游标的持久化与隔离、快照/增量应用、重复去重、缺口拒绝和版本保护。
 */
class OfflineSyncTest {
    @Test
    fun cursorStorePersistsIsolatesClearsAndRejectsCorruption() = runTest {
        val store = InMemoryLocalStore()
        val cursors = OfflineCursorStore(store)
        assertNull(cursors.load("a", "s1"))
        cursors.save("a", "s1", 5)
        cursors.save("a", "s2", 7)
        cursors.save("b", "s1", 9)

        val reopened = OfflineCursorStore(store)
        assertEquals(5L, reopened.load("a", "s1"))
        assertEquals(7L, reopened.load("a", "s2"))
        assertEquals(9L, reopened.load("b", "s1"))
        assertTrue(reopened.clear("a", "s1"))
        assertFalse(reopened.clear("a", "s1"))
        assertNull(reopened.load("a", "s1"))
        assertEquals(7L, reopened.load("a", "s2"))
        assertEquals(9L, reopened.load("b", "s1"))

        assertFailsWith<IllegalArgumentException> { cursors.save(" ", "s1", 1) }
        assertFailsWith<IllegalArgumentException> { cursors.save("a", "", 1) }
        assertFailsWith<IllegalArgumentException> { cursors.save("a", "s1", -1) }
        assertFailsWith<IllegalArgumentException> { cursors.load("a", " ") }
        assertFailsWith<IllegalArgumentException> { cursors.clear(" ", "s1") }
        store.putString("offline.cursor:broken", "s1", "not-a-number")
        assertFailsWith<IllegalStateException> { OfflineCursorStore(store).load("broken", "s1") }
    }

    @Test
    fun applyChangesPersistsSnapshotAndIncrementsAcrossRestartWhileIgnoringDuplicates() = runTest {
        val store = InMemoryLocalStore()
        val repository = repository(store)
        val cursors = OfflineCursorStore(store)
        val sync = OfflineSync(repository, cursors)
        val cursor = sync.applyChanges(
            "acc",
            "key",
            "sub",
            listOf(
                Change(3, "v3", snapshot = true),
                Change(4, "v4"),
                Change(5, "v5"),
                Change(5, "v5-duplicate"),
                Change(4, "v4-stale"),
            ),
        )
        assertEquals(5L, cursor)
        val cached = repository.cached("acc", "key")
        assertEquals("v5", cached?.value)
        assertEquals(5L, cached?.version)
        assertEquals(5L, OfflineCursorStore(store).load("acc", "sub"))

        val reopened = OfflineSync(repository(store), OfflineCursorStore(store))
        assertEquals(
            6L,
            reopened.applyChanges("acc", "key", "sub", listOf(Change(6, "v6"), Change(6, "v6-duplicate"))),
        )
        assertEquals("v6", repository.cached("acc", "key")?.value)
        assertEquals(6L, repository.cached("acc", "key")?.version)
        assertEquals(6L, reopened.applyChanges("acc", "key", "sub", emptyList()))
        assertEquals(6L, reopened.applyChanges("acc", "key", "sub", listOf(Change(4, "old"))))
        assertEquals("v6", repository.cached("acc", "key")?.value)

        assertEquals(
            7L,
            reopened.applyChanges("acc", "other-key", "other-subscription", listOf(Change(7, "other", true))),
        )
        assertEquals(6L, reopened.applyChanges("acc", "key", "sub", emptyList()))
        assertEquals("other", repository.cached("acc", "other-key")?.value)
        assertEquals(7L, OfflineCursorStore(store).load("acc", "other-subscription"))
    }

    @Test
    fun applyChangesRequiresSnapshotAndRejectsGapsWithoutAdvancingPastThem() = runTest {
        val store = InMemoryLocalStore()
        val repository = repository(store)
        val cursors = OfflineCursorStore(store)
        val sync = OfflineSync(repository, cursors)

        assertFailsWith<OfflineSyncException> {
            sync.applyChanges("acc", "key", "sub", listOf(Change(1, "v1")))
        }
        assertNull(cursors.load("acc", "sub"))
        assertNull(repository.cached("acc", "key"))

        assertEquals(5L, sync.applyChanges("acc", "key", "sub", listOf(Change(5, "v5", snapshot = true))))
        val gap = assertFailsWith<OfflineSyncGapException> {
            sync.applyChanges("acc", "key", "sub", listOf(Change(7, "v7")))
        }
        assertEquals(5L, gap.expectedRevision)
        assertEquals(7L, gap.actualRevision)
        assertEquals(5L, cursors.load("acc", "sub"))
        assertEquals("v5", repository.cached("acc", "key")?.value)
        assertEquals(5L, repository.cached("acc", "key")?.version)

        assertEquals(6L, sync.applyChanges("acc", "key", "sub", listOf(Change(6, "v6"))))
        val laterGap = assertFailsWith<OfflineSyncGapException> {
            sync.applyChanges("acc", "key", "sub", listOf(Change(7, "v7"), Change(9, "v9")))
        }
        assertEquals(7L, laterGap.expectedRevision)
        assertEquals(9L, laterGap.actualRevision)
        assertEquals(7L, cursors.load("acc", "sub"))
        assertEquals("v7", repository.cached("acc", "key")?.value)
        assertEquals(8L, sync.applyChanges("acc", "key", "sub", listOf(Change(8, "v8"))))

        assertFailsWith<IllegalArgumentException> {
            sync.applyChanges("acc", "key", "sub", listOf(Change(-1, "bad", snapshot = true)))
        }
        assertEquals(8L, cursors.load("acc", "sub"))
        assertEquals("v8", repository.cached("acc", "key")?.value)
    }

    @Test
    fun newerCacheVersionIsKeptForIncrementsButSnapshotCanResetIt() = runTest {
        val store = InMemoryLocalStore()
        val repository = repository(store)
        val cursors = OfflineCursorStore(store)
        repository.writeThrough("acc", "key", "newer", version = 10)
        cursors.save("acc", "sub", 4)
        val sync = OfflineSync(repository, cursors)

        assertEquals(
            6L,
            sync.applyChanges("acc", "key", "sub", listOf(Change(5, "older-5"), Change(6, "older-6"))),
        )
        assertEquals(6L, cursors.load("acc", "sub"))
        assertEquals("newer", repository.cached("acc", "key")?.value)
        assertEquals(10L, repository.cached("acc", "key")?.version)

        assertEquals(
            2L,
            sync.applyChanges("acc", "key", "sub", listOf(Change(2, "snapshot-reset", snapshot = true))),
        )
        assertEquals(2L, cursors.load("acc", "sub"))
        assertEquals("snapshot-reset", repository.cached("acc", "key")?.value)
        assertEquals(2L, repository.cached("acc", "key")?.version)
    }
}

private fun repository(store: InMemoryLocalStore): OfflineRepository<String> =
    OfflineRepository(store, StringOfflineCodec, clock = { 1_000L })
