package io.kotandem.cache.store

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: CacheStoreTest
 * Description: 验证批量接口默认实现按顺序委托单键操作。
 */
class CacheStoreTest {
    @Test
    fun defaultGetAllDelegatesToGetInOrder() = runTest {
        val store = RecordingStore()
        assertTrue(store.getAll(listOf("a", "b")).isEmpty())
        assertEquals(listOf("get:a", "get:b"), store.operations)
    }

    @Test
    fun defaultApplyAllDelegatesPutAndRemoveInOrder() = runTest {
        val store = RecordingStore()
        store.applyAll(
            listOf(
                CacheWrite.Put("a", byteArrayOf(1), 5),
                CacheWrite.Remove("a"),
            ),
        )
        assertEquals(listOf("put:a:5", "remove:a"), store.operations)
    }
}

/** 记录每次单键调用的最小 CacheStore，不覆盖批量默认实现。 */
private class RecordingStore : CacheStore {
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
