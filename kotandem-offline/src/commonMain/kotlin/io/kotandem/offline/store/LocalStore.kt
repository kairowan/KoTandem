package io.kotandem.offline.store

/**
 * 按命名空间隔离字符串与字节值的客户端本地 KV 端口，为缓存、写队列和游标提供统一持久化边界。
 *
 * 调用方用账户拼接命名空间以隔离数据，存储实现不解析账户。命名空间与键必须非空，值为二进制数据时
 * 不能通过字符串接口读取。所有挂起方法在存储实现内部串行化并发访问，不吞存储异常；取消按协程语义传播。
 * 未命中的读取返回 null，删除返回操作前是否存在。
 */
interface LocalStore {
    /** 读取字符串值；未命中或该键保存的是字节值时返回 null。 */
    suspend fun getString(namespace: String, key: String): String?

    /** 覆盖字符串值，并使同一键上的旧字节值失效。 */
    suspend fun putString(namespace: String, key: String, value: String)

    /** 读取字节值副本；未命中或该键保存的是字符串值时返回 null。 */
    suspend fun getBytes(namespace: String, key: String): ByteArray?

    /** 复制并覆盖字节值，调用方后续修改输入数组不会影响存储内容。 */
    suspend fun putBytes(namespace: String, key: String, value: ByteArray)

    /** 列出指定命名空间中以 [prefix] 开头的键，按字典序升序返回；空前缀匹配全部键。 */
    suspend fun list(namespace: String, prefix: String = ""): List<String>

    /** 删除字符串或字节值，返回该键在删除前是否存在。 */
    suspend fun delete(namespace: String, key: String): Boolean

    /** 批量读取指定命名空间下多个键的字符串值；未命中或保存为字节值的键不在结果中。 */
    suspend fun getStrings(namespace: String, keys: Collection<String>): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        if (keys.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (key in keys) {
            requireOfflineIdentifier(key, "key")
            if (key !in result) {
                getString(namespace, key)?.let { result[key] = it }
            }
        }
        return result
    }

    /** 批量读取指定命名空间中以 [prefix] 开头的全部字符串值，按键字典序升序返回；字节值不包含在结果中。 */
    suspend fun getAllStrings(namespace: String, prefix: String = ""): Map<String, String> {
        val keys = list(namespace, prefix)
        return getStrings(namespace, keys)
    }

    /** 读取只允许文本的命名空间。队列中混入二进制或丢失记录时必须停止，不能越过损坏的队首。 */
    suspend fun readTextNamespace(namespace: String): Map<String, String> {
        val entries = getAllStrings(namespace)
        check(entries.keys == list(namespace).toSet()) { "Invalid text namespace" }
        return entries
    }

    /** 批量覆盖多个字符串值，并使同一键上的旧字节值失效。 */
    suspend fun putStrings(namespace: String, entries: Map<String, String>) {
        requireOfflineIdentifier(namespace, "namespace")
        for (key in entries.keys) {
            requireOfflineIdentifier(key, "key")
        }
        for ((key, value) in entries) {
            putString(namespace, key, value)
        }
    }

    /** 批量删除指定命名空间下的多个键，返回实际删除的键数量。 */
    suspend fun deleteAll(namespace: String, keys: Collection<String>): Int {
        requireOfflineIdentifier(namespace, "namespace")
        if (keys.isEmpty()) return 0
        val distinct = LinkedHashSet<String>(keys.size)
        for (key in keys) {
            requireOfflineIdentifier(key, "key")
            distinct.add(key)
        }
        var removed = 0
        for (key in distinct) {
            if (delete(namespace, key)) removed++
        }
        return removed
    }

    /** 删除指定命名空间中以 [prefix] 开头的全部字符串与字节值，返回实际删除的键数量。 */
    suspend fun deleteNamespace(namespace: String, prefix: String = ""): Int {
        val keys = list(namespace, prefix)
        return deleteAll(namespace, keys)
    }
}

/** 同一协程作用域内的存储调用加入一次事务，异常或取消时回滚。 */
interface TransactionalLocalStore : LocalStore {
    suspend fun <T> transaction(block: suspend () -> T): T
}
