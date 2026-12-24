package io.kotandem.offline.store

import kotlinx.coroutines.asPromise
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.js.Promise

/**
 * Project Name: KoTandem
 * Class Name: BrowserLocalStore
 * Description: 使用同源 Web Locks 和单条 localStorage 文档事务保存浏览器离线数据。
 *
 * 仅适用于支持 Web Locks 的安全上下文和小型明文缓存，禁止保存令牌。每个事务重新读取，
 * 成功时一次替换；浏览器禁用存储、配额耗尽或数据损坏时向调用方报告失败。
 * 事务块只执行本地操作，不能嵌套访问其他文档。一个账号仍应由一个同步器负责提交。
 */
class BrowserLocalStore(name: String) : TransactionalLocalStore {
    private val document = "io.kotandem.offline.$name"

    init {
        requireOfflineIdentifier(name, "store name")
    }

    /**
     * Project Name: KoTandem
     * Class Name: Snapshot
     * Description: 在当前协程事务内复用同一文档的未提交变更。
     */
    private class Snapshot(val document: String, val store: LocalStore) : AbstractCoroutineContextElement(Key) {
        /**
         * Project Name: KoTandem
         * Class Name: Key
         * Description: 从协程上下文查找当前浏览器文档事务。
         */
        companion object Key : CoroutineContext.Key<Snapshot>
    }

    override suspend fun <T> transaction(block: suspend () -> T): T {
        val active = currentCoroutineContext()[Snapshot]
        if (active != null) {
            check(active.document == document) { "Cannot nest different browser stores" }
            return block()
        }
        return coroutineScope {
            val locks = js("navigator.locks")
            check(locks != null) { "Web Locks unavailable" }
            val request = locks.request(document, { _: dynamic ->
                async {
                    val storage = js("window.localStorage")
                    var next: String? = null
                    val store = JsonFileLocalStore({ storage.getItem(document) as String? }, { next = it })
                    val result = withContext(Snapshot(document, store)) { block() }
                    currentCoroutineContext().ensureActive()
                    next?.let { storage.setItem(document, it) }
                    result
                }.asPromise()
            }) as Promise<T>
            request.await()
        }
    }

    private suspend fun <T> access(block: suspend (LocalStore) -> T): T =
        transaction { block(checkNotNull(currentCoroutineContext()[Snapshot]).store) }

    override suspend fun getString(namespace: String, key: String): String? = access { it.getString(namespace, key) }
    override suspend fun getBytes(namespace: String, key: String): ByteArray? = access { it.getBytes(namespace, key) }
    override suspend fun putString(namespace: String, key: String, value: String): Unit =
        access { it.putString(namespace, key, value) }

    override suspend fun putBytes(namespace: String, key: String, value: ByteArray): Unit {
        val copy = value.copyOf()
        access { it.putBytes(namespace, key, copy) }
    }

    override suspend fun delete(namespace: String, key: String): Boolean = access { it.delete(namespace, key) }
    override suspend fun list(namespace: String, prefix: String): List<String> = access { it.list(namespace, prefix) }
    override suspend fun getStrings(namespace: String, keys: Collection<String>): Map<String, String> =
        access { it.getStrings(namespace, keys) }

    override suspend fun getAllStrings(namespace: String, prefix: String): Map<String, String> =
        access { it.getAllStrings(namespace, prefix) }

    override suspend fun readTextNamespace(namespace: String): Map<String, String> =
        access { it.readTextNamespace(namespace) }

    override suspend fun putStrings(namespace: String, entries: Map<String, String>): Unit =
        access { it.putStrings(namespace, entries) }

    override suspend fun deleteAll(namespace: String, keys: Collection<String>): Int =
        access { it.deleteAll(namespace, keys) }

    override suspend fun deleteNamespace(namespace: String, prefix: String): Int =
        access { it.deleteNamespace(namespace, prefix) }
}
