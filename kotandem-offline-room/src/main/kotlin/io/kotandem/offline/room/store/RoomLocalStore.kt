package io.kotandem.offline.room.store

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import io.kotandem.offline.store.TransactionalLocalStore

/** 同一命名空间下文本与字节值共享主键，写入时整体覆盖。 */
@Entity(tableName = "offline_entries", primaryKeys = ["scope", "entryKey"])
data class RoomEntry(val scope: String, val entryKey: String, val content: String?, val bytes: ByteArray?)

/** 允许应用把离线表合并到已有的 Room 数据库。 */
@Dao
interface OfflineDao {
    @Query("SELECT * FROM offline_entries WHERE scope = :scope AND entryKey = :key")
    suspend fun get(scope: String, key: String): RoomEntry?

    @Upsert
    suspend fun put(entry: RoomEntry)

    @Query("SELECT entryKey FROM offline_entries WHERE scope = :scope")
    suspend fun keys(scope: String): List<String>

    @Query("DELETE FROM offline_entries WHERE scope = :scope AND entryKey = :key")
    suspend fun remove(scope: String, key: String): Int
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
}
