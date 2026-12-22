package io.kotandem.cache.policy

import io.kotandem.cache.codec.CacheCodec
import io.kotandem.cache.store.CacheStore
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.cache.store.CacheWrite
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark

/** 记录命中来源、加载耗时以及合并和降级次数的测试观察器。 */
internal class RecordingObserver : CacheObserver {
    val hits = mutableListOf<CacheHitSource>()
    val loads = mutableListOf<Duration>()
    var merged = 0
    var degraded = 0

    override fun onHit(source: CacheHitSource) {
        hits += source
    }

    override fun onLoad(duration: Duration) {
        loads += duration
    }

    override fun onMerged() {
        merged++
    }

    override fun onDegraded() {
        degraded++
    }
}

/** 按 UTF-8 编解码字符串并拒绝无效字节序列的测试编解码器。 */
internal object StringCodec : CacheCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()

    override fun decode(bytes: ByteArray): String = bytes.decodeToString(throwOnInvalidSequence = true)
}

/** 带单调时钟过期和故障注入的内存 CacheStore，并记录批量入口的调用次数。 */
internal class MemoryCacheStore(private val clock: TestTimeSource) : CacheStore {
    val values = mutableMapOf<String, ByteArray>()
    val ttls = mutableMapOf<String, Int>()
    private val expiresAt = mutableMapOf<String, TimeMark>()
    var getCalls = 0
    var getAllCalls = 0
    var putCalls = 0
    var applyCalls = 0
    var removeCalls = 0
    var failGet = false
    var failGetAll = false
    var failPut = false
    var failApply = false
    var failRemove = false
    var beforeRemove: (suspend (String) -> Unit)? = null
    var beforeApplyAll: (suspend (List<CacheWrite>) -> Unit)? = null

    private fun available(key: String): Boolean {
        val expiry = expiresAt[key] ?: return false
        if (expiry.hasPassedNow()) {
            values.remove(key)
            ttls.remove(key)
            expiresAt.remove(key)
            return false
        }
        return true
    }

    private fun store(key: String, value: ByteArray, ttlSeconds: Int) {
        values[key] = value.copyOf()
        ttls[key] = ttlSeconds
        expiresAt[key] = clock.markNow() + ttlSeconds.seconds
    }

    private fun drop(key: String): Boolean {
        ttls.remove(key)
        expiresAt.remove(key)
        return values.remove(key) != null
    }

    override suspend fun get(key: String): ByteArray? {
        getCalls++
        if (failGet) throw CacheUnavailable()
        return if (available(key)) values.getValue(key).copyOf() else null
    }

    override suspend fun put(key: String, value: ByteArray, ttlSeconds: Int) {
        putCalls++
        if (failPut) throw CacheUnavailable()
        store(key, value, ttlSeconds)
    }

    override suspend fun remove(key: String): Boolean {
        removeCalls++
        if (failRemove) throw CacheUnavailable()
        beforeRemove?.invoke(key)
        return drop(key)
    }

    override suspend fun getAll(keys: List<String>): Map<String, ByteArray> {
        getAllCalls++
        if (failGetAll) throw CacheUnavailable()
        val result = LinkedHashMap<String, ByteArray>()
        for (key in keys) {
            if (available(key)) result[key] = values.getValue(key).copyOf()
        }
        return result
    }

    override suspend fun applyAll(writes: List<CacheWrite>) {
        applyCalls++
        if (failApply) throw CacheUnavailable()
        beforeApplyAll?.invoke(writes)
        for (write in writes) {
            when (write) {
                is CacheWrite.Put -> store(write.key, write.value, write.ttlSeconds)
                is CacheWrite.Remove -> drop(write.key)
            }
        }
    }
}

/** 不覆盖批量入口的 CacheStore，用于验证接口默认实现逐键委托并保持顺序。 */
internal class DefaultBatchStore : CacheStore {
    val operations = mutableListOf<String>()

    override suspend fun get(key: String): ByteArray? {
        operations += "get:$key"
        return null
    }

    override suspend fun put(key: String, value: ByteArray, ttlSeconds: Int) {
        operations += "put:$key:$ttlSeconds"
    }

    override suspend fun remove(key: String): Boolean {
        operations += "remove:$key"
        return true
    }
}

/** 可手动推进的可注入墙上时钟，用于验证绝对到期时间与剩余有效期继承。 */
internal class TestWallClock(var nowMillis: Long = 1_000_000L) : CacheWallClock {
    override fun nowMillis(): Long = nowMillis
}
