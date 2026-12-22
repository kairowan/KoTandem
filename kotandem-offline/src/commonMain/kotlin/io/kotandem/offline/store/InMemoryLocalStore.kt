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

    private fun validate(namespace: String, key: String) {
        requireOfflineIdentifier(namespace, "namespace")
        requireOfflineIdentifier(key, "key")
    }
}
