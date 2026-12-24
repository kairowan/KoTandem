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

    override suspend fun getStrings(namespace: String, keys: Collection<String>): Map<String, String> {
        val scope = encoded(namespace)
        val distinct = LinkedHashSet<String>(keys.size)
        val encodedKeys = LinkedHashMap<String, String>(keys.size)
        for (key in keys) {
            if (distinct.add(key)) encodedKeys[key] = encoded(key)
        }
        if (distinct.isEmpty()) return emptyMap()
        val fetched = HashMap<String, String>(distinct.size)
        database.transaction {
            for (chunk in distinct.toList().chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val params = Array(chunk.size + 2) { index ->
                    when (index) {
                        0 -> scope
                        1 -> "text"
                        else -> encodedKeys.getValue(chunk[index - 2])
                    }
                }
                for (row in query(
                    "SELECT entry_key, content FROM offline_v1 WHERE scope=? AND kind=? AND entry_key IN ($placeholders)",
                    *params,
                )) {
                    val key = checkNotNull(row[0]).hexToByteArray().decodeToString(throwOnInvalidSequence = true)
                    val value = checkNotNull(row[1]).hexToByteArray().decodeToString(throwOnInvalidSequence = true)
                    fetched[key] = value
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
        val scope = encoded(namespace)
        val entries = database.transaction {
            query("SELECT entry_key, content FROM offline_v1 WHERE scope=? AND kind=?", scope, "text")
                .map { row ->
                    checkNotNull(row[0]).hexToByteArray().decodeToString(throwOnInvalidSequence = true) to
                        checkNotNull(row[1]).hexToByteArray().decodeToString(throwOnInvalidSequence = true)
                }
                .filter { (key, _) -> key.startsWith(prefix) }
                .sortedBy { it.first }
        }
        val result = LinkedHashMap<String, String>(entries.size)
        for ((key, value) in entries) result[key] = value
        return result
    }

    override suspend fun readTextNamespace(namespace: String): Map<String, String> = database.transaction {
        query("SELECT entry_key, kind, content FROM offline_v1 WHERE scope=?", encoded(namespace)).associate { row ->
            check(row[1] == "text") { "Invalid text namespace" }
            checkNotNull(row[0]).hexToByteArray().decodeToString(throwOnInvalidSequence = true) to
                checkNotNull(row[2]).hexToByteArray().decodeToString(throwOnInvalidSequence = true)
        }
    }

    override suspend fun putStrings(namespace: String, entries: Map<String, String>) {
        val scope = encoded(namespace)
        if (entries.isEmpty()) return
        val prepared = entries.map { (key, value) -> encoded(key) to value.encodeToByteArray().toHexString() }
        database.transaction {
            for ((encodedKey, encodedValue) in prepared) {
                query(
                    "INSERT OR REPLACE INTO offline_v1 (scope, entry_key, kind, content) VALUES (?, ?, ?, ?)",
                    scope, encodedKey, "text", encodedValue,
                )
            }
        }
    }

    override suspend fun deleteAll(namespace: String, keys: Collection<String>): Int {
        val scope = encoded(namespace)
        val distinct = LinkedHashSet<String>(keys.size)
        for (key in keys) distinct.add(encoded(key))
        if (distinct.isEmpty()) return 0
        return database.transaction {
            var removed = 0
            for (chunk in distinct.toList().chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val params = Array(chunk.size + 1) { index ->
                    if (index == 0) scope else chunk[index - 1]
                }
                query("DELETE FROM offline_v1 WHERE scope=? AND entry_key IN ($placeholders)", *params)
                removed += checkNotNull(query("SELECT changes()").single().single()).toInt()
            }
            removed
        }
    }

    override suspend fun deleteNamespace(namespace: String, prefix: String): Int {
        val scope = encoded(namespace)
        if (prefix.isEmpty()) {
            return database.transaction {
                query("DELETE FROM offline_v1 WHERE scope=?", scope)
                checkNotNull(query("SELECT changes()").single().single()).toInt()
            }
        }
        val matched = list(namespace, prefix)
        return deleteAll(namespace, matched)
    }

    suspend fun close() = withContext(NonCancellable) { database.close() }
}
