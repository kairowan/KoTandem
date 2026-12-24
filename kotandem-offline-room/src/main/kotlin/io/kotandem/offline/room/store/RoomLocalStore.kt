package io.kotandem.offline.room.store

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import io.kotandem.offline.store.TransactionalLocalStore

private const val SQLITE_BATCH_SIZE = 500

/** 同一命名空间下文本与字节值共享主键，写入时整体覆盖。 */
@Entity(tableName = "offline_entries", primaryKeys = ["scope", "entryKey"])
data class RoomEntry(val scope: String, val entryKey: String, val content: String?, val bytes: ByteArray?)

/** 允许应用把离线表合并到已有的 Room 数据库。 */
@Dao
interface OfflineDao {
    @Query("SELECT * FROM offline_entries WHERE scope = :scope AND entryKey = :key")
    suspend fun get(scope: String, key: String): RoomEntry?

    @Query("SELECT * FROM offline_entries WHERE scope = :scope AND entryKey IN (:keys) AND content IS NOT NULL")
    suspend fun getTexts(scope: String, keys: List<String>): List<RoomEntry>

    @Query("SELECT * FROM offline_entries WHERE scope = :scope AND content IS NOT NULL ORDER BY entryKey ASC")
    suspend fun allTexts(scope: String): List<RoomEntry>

    @Query("SELECT scope, entryKey, content, NULL AS bytes FROM offline_entries WHERE scope = :scope")
    suspend fun namespaceEntries(scope: String): List<RoomEntry>

    @Upsert
    suspend fun put(entry: RoomEntry)

    @Upsert
    suspend fun putAll(entries: List<RoomEntry>)

    @Query("SELECT entryKey FROM offline_entries WHERE scope = :scope")
    suspend fun keys(scope: String): List<String>

    @Query("DELETE FROM offline_entries WHERE scope = :scope AND entryKey = :key")
    suspend fun remove(scope: String, key: String): Int

    @Query("DELETE FROM offline_entries WHERE scope = :scope AND entryKey IN (:keys)")
    suspend fun removeMany(scope: String, keys: List<String>): Int

    @Query("DELETE FROM offline_entries WHERE scope = :scope")
    suspend fun removeScope(scope: String): Int
}

/** 独立使用时由 Android 应用创建并持有数据库的生命周期。 */
@Database(entities = [RoomEntry::class], version = 1, exportSchema = true)
abstract class OfflineRoomDatabase : RoomDatabase() {
    abstract fun offlineDao(): OfflineDao
}

/** 将 Room 的挂起事务用于同一数据库中的缓存和游标提交。 */
class RoomLocalStore(private val database: RoomDatabase, private val dao: OfflineDao) : TransactionalLocalStore {
    constructor(database: OfflineRoomDatabase) : this(database, database.offlineDao())

    override suspend fun <T> transaction(block: suspend () -> T): T = database.withTransaction(block)

    private fun checked(scope: String, key: String): String {
        require(scope.isNotBlank() && key.isNotBlank())
        return key
    }

    override suspend fun getString(namespace: String, key: String): String? =
        dao.get(namespace, checked(namespace, key))?.content

    override suspend fun getBytes(namespace: String, key: String): ByteArray? =
        dao.get(namespace, checked(namespace, key))?.bytes?.copyOf()

    override suspend fun putString(namespace: String, key: String, value: String) =
        dao.put(RoomEntry(namespace, checked(namespace, key), value, null))

    override suspend fun putBytes(namespace: String, key: String, value: ByteArray) =
        dao.put(RoomEntry(namespace, checked(namespace, key), null, value.copyOf()))

    override suspend fun delete(namespace: String, key: String): Boolean =
        dao.remove(namespace, checked(namespace, key)) > 0

    override suspend fun list(namespace: String, prefix: String): List<String> {
        require(namespace.isNotBlank())
        return dao.keys(namespace).filter { it.startsWith(prefix) }.sorted()
    }

    override suspend fun getStrings(namespace: String, keys: Collection<String>): Map<String, String> {
        require(namespace.isNotBlank())
        val distinct = LinkedHashSet<String>(keys.size)
        for (key in keys) {
            distinct.add(checked(namespace, key))
        }
        if (distinct.isEmpty()) return emptyMap()
        val fetched = HashMap<String, String>(distinct.size)
        val chunks = distinct.toList().chunked(SQLITE_BATCH_SIZE)
        if (chunks.size == 1) {
            for (entry in dao.getTexts(namespace, chunks[0])) {
                entry.content?.let { fetched[entry.entryKey] = it }
            }
        } else {
            database.withTransaction {
                for (chunk in chunks) {
                    for (entry in dao.getTexts(namespace, chunk)) {
                        entry.content?.let { fetched[entry.entryKey] = it }
                    }
                }
            }
        }
        val ordered = LinkedHashMap<String, String>(fetched.size)
        for (key in distinct) {
            fetched[key]?.let { ordered[key] = it }
        }
        return ordered
    }

    override suspend fun getAllStrings(namespace: String, prefix: String): Map<String, String> {
        require(namespace.isNotBlank())
        val rows = dao.allTexts(namespace)
        if (rows.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>(rows.size)
        for (entry in rows) {
            val text = entry.content ?: continue
            if (prefix.isEmpty() || entry.entryKey.startsWith(prefix)) {
                result[entry.entryKey] = text
            }
        }
        return result
    }

    override suspend fun readTextNamespace(namespace: String): Map<String, String> {
        require(namespace.isNotBlank())
        return dao.namespaceEntries(namespace).associate { row ->
            row.entryKey to checkNotNull(row.content) { "Invalid text namespace" }
        }
    }

    override suspend fun putStrings(namespace: String, entries: Map<String, String>) {
        require(namespace.isNotBlank())
        if (entries.isEmpty()) return
        val rows = entries.map { (key, value) -> RoomEntry(namespace, checked(namespace, key), value, null) }
        database.withTransaction {
            for (chunk in rows.chunked(SQLITE_BATCH_SIZE)) {
                dao.putAll(chunk)
            }
        }
    }

    override suspend fun deleteAll(namespace: String, keys: Collection<String>): Int {
        require(namespace.isNotBlank())
        val distinct = LinkedHashSet<String>(keys.size)
        for (key in keys) {
            distinct.add(checked(namespace, key))
        }
        if (distinct.isEmpty()) return 0
        return database.withTransaction {
            var removed = 0
            for (chunk in distinct.toList().chunked(SQLITE_BATCH_SIZE)) {
                removed += dao.removeMany(namespace, chunk)
            }
            removed
        }
    }

    override suspend fun deleteNamespace(namespace: String, prefix: String): Int {
        require(namespace.isNotBlank())
        if (prefix.isEmpty()) return dao.removeScope(namespace)
        return database.withTransaction {
            val matched = dao.keys(namespace).filter { it.startsWith(prefix) }
            var removed = 0
            for (chunk in matched.chunked(SQLITE_BATCH_SIZE)) {
                removed += dao.removeMany(namespace, chunk)
            }
            removed
        }
    }
}
