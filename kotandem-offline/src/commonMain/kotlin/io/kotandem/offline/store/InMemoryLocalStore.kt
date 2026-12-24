package io.kotandem.offline.store

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Project Name: KoTandem
 * Class Name: InMemoryLocalStore
 * Description: 用协程互斥锁保护的进程内 LocalStore 测试实现，不提供持久化或跨进程共享。
 *
 * 所有读写都在同一互斥锁内完成；字节值按调用边界复制，因此调用方不能通过修改返回数组破坏存储状态。
 * 实例销毁后数据全部丢失，生产持久化应换用文件或平台适配器。
 */
class InMemoryLocalStore : LocalStore {
    private val mutex = Mutex()
    private val texts = mutableMapOf<String, MutableMap<String, String>>()
    private val blobs = mutableMapOf<String, MutableMap<String, ByteArray>>()

    override suspend fun getString(namespace: String, key: String): String? {
        validate(namespace, key)
        return mutex.withLock { texts[namespace]?.get(key) }
    }

    override suspend fun putString(namespace: String, key: String, value: String) {
        validate(namespace, key)
        mutex.withLock {
            blobs[namespace]?.let { entries ->
                entries.remove(key)
                if (entries.isEmpty()) blobs.remove(namespace)
            }
            texts.getOrPut(namespace) { mutableMapOf() }[key] = value
        }
    }

    override suspend fun getBytes(namespace: String, key: String): ByteArray? {
        validate(namespace, key)
        return mutex.withLock { blobs[namespace]?.get(key)?.copyOf() }
    }

    override suspend fun putBytes(namespace: String, key: String, value: ByteArray) {
        validate(namespace, key)
        val stored = value.copyOf()
        mutex.withLock {
            texts[namespace]?.let { entries ->
                entries.remove(key)
                if (entries.isEmpty()) texts.remove(namespace)
            }
            blobs.getOrPut(namespace) { mutableMapOf() }[key] = stored
        }
    }

    override suspend fun list(namespace: String, prefix: String): List<String> {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            val keys = mutableSetOf<String>()
            texts[namespace]?.keys?.let(keys::addAll)
            blobs[namespace]?.keys?.let(keys::addAll)
            keys.filter { it.startsWith(prefix) }.sorted()
        }
    }

    override suspend fun delete(namespace: String, key: String): Boolean {
        validate(namespace, key)
        return mutex.withLock {
            val removedText = texts[namespace]?.let { entries ->
                val existed = entries.remove(key) != null
                if (entries.isEmpty()) texts.remove(namespace)
                existed
            } ?: false
            val removedBlob = blobs[namespace]?.let { entries ->
                val existed = entries.remove(key) != null
                if (entries.isEmpty()) blobs.remove(namespace)
                existed
            } ?: false
            removedText || removedBlob
        }
    }

    override suspend fun getStrings(namespace: String, keys: Collection<String>): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        for (key in keys) requireOfflineIdentifier(key, "key")
        if (keys.isEmpty()) return emptyMap()
        return mutex.withLock {
            val entries = texts[namespace] ?: return@withLock emptyMap()
            val result = LinkedHashMap<String, String>()
            for (key in keys) {
                if (key !in result) entries[key]?.let { result[key] = it }
            }
            result
        }
    }

    override suspend fun getAllStrings(namespace: String, prefix: String): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            val entries = texts[namespace] ?: return@withLock emptyMap()
            val result = LinkedHashMap<String, String>()
            for (key in entries.keys.filter { it.startsWith(prefix) }.sorted()) {
                result[key] = entries.getValue(key)
            }
            result
        }
    }

    override suspend fun readTextNamespace(namespace: String): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            check(blobs[namespace].isNullOrEmpty()) { "Invalid text namespace" }
            texts[namespace].orEmpty().toMap()
        }
    }

    override suspend fun putStrings(namespace: String, entries: Map<String, String>) {
        requireOfflineIdentifier(namespace, "namespace")
        for (key in entries.keys) requireOfflineIdentifier(key, "key")
        if (entries.isEmpty()) return
        mutex.withLock {
            val textEntries = texts.getOrPut(namespace) { mutableMapOf() }
            val blobEntries = blobs[namespace]
            for ((key, value) in entries) {
                blobEntries?.remove(key)
                textEntries[key] = value
            }
            if (blobEntries != null && blobEntries.isEmpty()) blobs.remove(namespace)
        }
    }

    override suspend fun deleteAll(namespace: String, keys: Collection<String>): Int {
        requireOfflineIdentifier(namespace, "namespace")
        val distinct = LinkedHashSet<String>(keys.size)
        for (key in keys) {
            requireOfflineIdentifier(key, "key")
            distinct.add(key)
        }
        if (distinct.isEmpty()) return 0
        return mutex.withLock {
            val textEntries = texts[namespace]
            val blobEntries = blobs[namespace]
            var removed = 0
            for (key in distinct) {
                val existed = (textEntries?.remove(key) != null) or (blobEntries?.remove(key) != null)
                if (existed) removed++
            }
            if (textEntries != null && textEntries.isEmpty()) texts.remove(namespace)
            if (blobEntries != null && blobEntries.isEmpty()) blobs.remove(namespace)
            removed
        }
    }

    override suspend fun deleteNamespace(namespace: String, prefix: String): Int {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            val keys = mutableSetOf<String>()
            texts[namespace]?.keys?.filterTo(keys) { it.startsWith(prefix) }
            blobs[namespace]?.keys?.filterTo(keys) { it.startsWith(prefix) }
            if (keys.isEmpty()) return@withLock 0
            val textEntries = texts[namespace]
            val blobEntries = blobs[namespace]
            for (key in keys) {
                textEntries?.remove(key)
                blobEntries?.remove(key)
            }
            if (textEntries != null && textEntries.isEmpty()) texts.remove(namespace)
            if (blobEntries != null && blobEntries.isEmpty()) blobs.remove(namespace)
            keys.size
        }
    }

    private fun validate(namespace: String, key: String) {
        requireOfflineIdentifier(namespace, "namespace")
        requireOfflineIdentifier(key, "key")
    }
}
