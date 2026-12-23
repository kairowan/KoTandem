package io.kotandem.app.client.repository

import io.kotandem.data.sqlite.connection.sqlite
import io.kotandem.offline.store.TransactionalLocalStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Project Name: KoTandem
 * Class Name: SqliteLocalStore
 * Description: 桌面端按主键读写离线记录，同一协程的嵌套调用加入外层 SQLite 事务。
 */
internal class SqliteLocalStore(path: String) : TransactionalLocalStore {
    private val database = sqlite(path)

    suspend fun initialize() {
        database.transaction {
            query(
                """CREATE TABLE IF NOT EXISTS offline_v1 (
                   scope TEXT NOT NULL, entry_key TEXT NOT NULL, kind TEXT NOT NULL, content TEXT NOT NULL,
                   PRIMARY KEY(scope, entry_key))""",
            )
        }
    }

    override suspend fun <T> transaction(block: suspend () -> T): T = database.transaction { block() }

    // 文本参数经 UTF-8 十六进制编码，保留内嵌零字符和二进制值。
    private fun encoded(value: String): String {
        require(value.isNotBlank())
        return value.encodeToByteArray().toHexString()
    }

    private suspend fun read(scope: String, key: String, kind: String): ByteArray? = database.transaction {
        query(
            "SELECT content FROM offline_v1 WHERE scope=? AND entry_key=? AND kind=?",
            encoded(scope), encoded(key), kind,
        ).singleOrNull()?.single()?.hexToByteArray()
    }

    private suspend fun write(scope: String, key: String, kind: String, value: String) {
        database.transaction {
            query(
                "INSERT OR REPLACE INTO offline_v1 (scope, entry_key, kind, content) VALUES (?, ?, ?, ?)",
                encoded(scope), encoded(key), kind, value,
            )
        }
    }

    override suspend fun getString(namespace: String, key: String): String? =
        read(namespace, key, "text")?.decodeToString(throwOnInvalidSequence = true)

    override suspend fun getBytes(namespace: String, key: String): ByteArray? = read(namespace, key, "bytes")

    override suspend fun putString(namespace: String, key: String, value: String) =
        write(namespace, key, "text", value.encodeToByteArray().toHexString())

    override suspend fun putBytes(namespace: String, key: String, value: ByteArray) =
        write(namespace, key, "bytes", value.toHexString())

    override suspend fun list(namespace: String, prefix: String): List<String> = database.transaction {
        query("SELECT entry_key FROM offline_v1 WHERE scope=?", encoded(namespace))
            .map { checkNotNull(it.single()).hexToByteArray().decodeToString(throwOnInvalidSequence = true) }
            .filter { it.startsWith(prefix) }.sorted()
    }

    override suspend fun delete(namespace: String, key: String): Boolean = database.transaction {
        query("DELETE FROM offline_v1 WHERE scope=? AND entry_key=?", encoded(namespace), encoded(key))
        query("SELECT changes()").single().single() == "1"
    }

    suspend fun close() = withContext(NonCancellable) { database.close() }
}
