package io.kotandem.offline.room.store

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.sync.OfflineCursorStore
import io.kotandem.offline.sync.OfflineSync
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Project Name: KoTandem
 * Class Name: RoomLocalStoreTest
 * Description: 在 Android 上验证真实 Room 事务、缓存游标回滚和二进制覆盖。
 */
class RoomLocalStoreTest {
    @Test
    fun keyStoreSurvivesReopeningAndIsolatesAccounts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = AndroidCredentialStore(context, "test")
        first.put("a", "示例")
        assertEquals("示例", AndroidCredentialStore(context, "test").get("a"))
        assertEquals(null, first.get("b"))
        assertEquals(null, AndroidCredentialStore(context, "other").get("a"))
        assertTrue(first.remove("a"))
        assertEquals(null, first.get("a"))
    }

    @Test
    fun rollbackWhenCursorFails() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, OfflineRoomDatabase::class.java).build()
        try {
            runBlocking {
                val store = RoomLocalStore(db)
                val cache = OfflineRepository(store, StringOfflineCodec)
                val cursors = OfflineCursorStore(store)
                val sync = OfflineSync(cache, cursors)
                sync.applyChanges("a", "p", "s", listOf(Change(1, "first", true)))
                db.openHelper.writableDatabase.execSQL(
                    """CREATE TRIGGER reject_cursor BEFORE UPDATE ON offline_entries
                       WHEN NEW.scope = 'offline.cursor:a' BEGIN SELECT RAISE(ABORT, 'test'); END""",
                )
                val result = runCatching { sync.applyChanges("a", "p", "s", listOf(Change(2, "second"))) }
                assertTrue(result.isFailure)
                assertEquals("first", cache.cached("a", "p")?.value)
                assertEquals(1L, cursors.load("a", "s"))
                store.putString("b", "k", "text")
                store.putBytes("b", "k", byteArrayOf(0, -1))
                assertEquals(null, store.getString("b", "k"))
                assertTrue(byteArrayOf(0, -1).contentEquals(store.getBytes("b", "k")))

                val large = (0 until 620).associate { index ->
                    val suffix = index.toString().padStart(4, '0')
                    "item-$suffix" to "value-$suffix"
                }
                store.putStrings("batch", large)
                assertEquals(large, store.getAllStrings("batch"))
                assertEquals(large, store.readTextNamespace("batch"))
                assertTrue(runCatching { store.readTextNamespace("b") }.exceptionOrNull() is IllegalStateException)
                assertEquals(620, store.getStrings("batch", large.keys).size)
                assertEquals(large.entries.take(10).associate { it.toPair() }, store.getAllStrings("batch", prefix = "item-000"))
                assertEquals(620, store.deleteAll("batch", large.keys))
                assertTrue(store.getAllStrings("batch").isEmpty())
                store.putStrings("clear-me", mapOf("a" to "1", "b" to "2"))
                assertEquals(2, store.deleteNamespace("clear-me"))
                assertTrue(store.list("clear-me").isEmpty())
            }
        } finally {
            db.close()
        }
    }
}
