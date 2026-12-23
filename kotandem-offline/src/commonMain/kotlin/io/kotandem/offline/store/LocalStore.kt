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
}

/** 同一协程作用域内的存储调用加入一次事务，异常或取消时回滚。 */
interface TransactionalLocalStore : LocalStore {
    suspend fun <T> transaction(block: suspend () -> T): T
}
