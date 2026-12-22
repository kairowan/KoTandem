package io.kotandem.cache.store

/** 按键读写有期限的二进制值。未命中返回 null，存储故障抛出 [CacheUnavailable]。 */
interface CacheStore {
    /** 返回该键当前的完整内容，不续期。 */
    suspend fun get(key: String): ByteArray?

    /** 覆盖指定键并设置正数秒的过期时间。 */
    suspend fun put(key: String, value: ByteArray, ttlSeconds: Int)

    /** 删除指定键，返回该键是否原本存在。 */
    suspend fun remove(key: String): Boolean

    /**
     * 批量读取存在的键，未命中的键不出现在结果中。默认逐键调用 [get]。
     * 适配器可以用 pipeline 合并为一次往返；返回的字节数组长度和内容与单键读取一致。
     */
    suspend fun getAll(keys: List<String>): Map<String, ByteArray> {
        val values = mutableMapOf<String, ByteArray>()
        for (key in keys) {
            get(key)?.let { values[key] = it }
        }
        return values
    }

    /**
     * 按给定顺序执行写入和删除。默认逐条调用 [put] 或 [remove]。
     * 适配器可以用 pipeline 合并为一次往返，但批量不是事务：失败前可能已经部分生效，且不得自动重放。
     */
    suspend fun applyAll(writes: List<CacheWrite>) {
        for (write in writes) {
            when (write) {
                is CacheWrite.Put -> put(write.key, write.value, write.ttlSeconds)
                is CacheWrite.Remove -> remove(write.key)
            }
        }
    }
}

/** 与后端通信失败或收到无效响应。错误不含地址、键、值或驱动返回的原始文本。 */
class CacheUnavailable : Exception("Cache unavailable")

/** 批量缓存修改中的一条命令。 */
sealed interface CacheWrite {
    /** 要操作的缓存键。 */
    val key: String

    /**
     * Project Name: KoTandem
     * Class Name: Put
     * Description: 覆盖一个键并设置正数秒的过期时间。
     */
    data class Put(override val key: String, val value: ByteArray, val ttlSeconds: Int) : CacheWrite {
        init {
            require(ttlSeconds > 0)
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: Remove
     * Description: 删除一个键，忽略该键是否原本存在。
     */
    data class Remove(override val key: String) : CacheWrite
}
