package io.kotandem.offline.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: LocalStoreTest
 * Description: 验证内存与 Okio JSON 文件存储的命名空间隔离、类型区分、字节所有权、并发安全和重启持久化。
 */
class LocalStoreTest {
    @Test
    fun bothStoresHonorNamespacePrefixDeleteAndTypedValues() = runTest {
        assertStoreContract(InMemoryLocalStore())
        if (testFileStorageAvailable()) {
            val path = testStorePath("contract")
            try {
                assertStoreContract(JsonFileLocalStore(path))
            } finally {
                deleteTestStoreFile(path)
            }
        }
    }

    @Test
    fun inMemoryStoreSerializesConcurrentWriters() = runTest {
        val store = InMemoryLocalStore()
        coroutineScope {
            List(64) { index ->
                async(Dispatchers.Default) {
                    store.putString("shared", "text-$index", "value-$index")
                    store.putBytes("shared", "blob-$index", byteArrayOf(index.toByte(), 7))
                    assertContentEquals(byteArrayOf(index.toByte(), 7), store.getBytes("shared", "blob-$index"))
                    assertEquals("value-$index", store.getString("shared", "text-$index"))
                }
            }.awaitAll()
        }
        assertEquals(128, store.list("shared").size)
        assertEquals("value-42", store.getString("shared", "text-42"))
        assertContentEquals(byteArrayOf(9, 7), store.getBytes("shared", "blob-9"))
    }

    @Test
    fun jsonFileStorePersistsAcrossInstancesOrRejectsUnsupportedStorage() = runTest {
        if (!testFileStorageAvailable()) {
            val store = JsonFileLocalStore("unavailable.json")
            assertFailsWith<UnsupportedOperationException> { store.getString("account:a", "alpha") }
            assertFailsWith<UnsupportedOperationException> { store.putString("account:a", "alpha", "one") }
            return@runTest
        }
        val path = testStorePath("persistence")
        try {
            val first = JsonFileLocalStore(path)
            first.putString("account:a", "alpha", "one")
            first.putBytes("account:a", "blob", byteArrayOf(1, 2, 3, -4))
            first.putString("account:b", "alpha", "two")
            coroutineScope {
                List(24) { index ->
                    async(Dispatchers.Default) {
                        first.putString("concurrent", "key-$index", "value-$index")
                    }
                }.awaitAll()
            }

            val reopened = JsonFileLocalStore(path)
            assertEquals("one", reopened.getString("account:a", "alpha"))
            assertEquals("two", reopened.getString("account:b", "alpha"))
            assertContentEquals(byteArrayOf(1, 2, 3, -4), reopened.getBytes("account:a", "blob"))
            assertEquals(24, reopened.list("concurrent").size)
            assertTrue(reopened.delete("account:a", "alpha"))
            assertFalse(reopened.delete("account:a", "alpha"))

            val third = JsonFileLocalStore(path)
            assertNull(third.getString("account:a", "alpha"))
            assertEquals("two", third.getString("account:b", "alpha"))
            assertEquals(listOf("key-0"), third.list("concurrent", prefix = "key-0"))
            assertEquals(11, third.list("concurrent", prefix = "key-1").size)
        } finally {
            deleteTestStoreFile(path)
        }
    }

    @Test
    fun secureCredentialMemoryStoreIsAccountScopedAndRejectsBlanks() = runTest {
        val store = InMemorySecureCredentialStore()
        assertNull(store.get("a"))
        store.put("a", "secret-a")
        store.put("b", "secret-b")
        assertEquals("secret-a", store.get("a"))
        assertEquals("secret-b", store.get("b"))
        assertTrue(store.remove("a"))
        assertFalse(store.remove("a"))
        assertNull(store.get("a"))
        assertFailsWith<IllegalArgumentException> { store.get(" ") }
        assertFailsWith<IllegalArgumentException> { store.put("a", " ") }
    }
}

private suspend fun assertStoreContract(store: LocalStore) {
    store.putString("account:a", "key", "one")
    store.putString("account:b", "key", "two")
    store.putBytes("account:a", "blob", byteArrayOf(0, 1, 2, -1))
    store.putString("account:a", "other", "other-value")

    assertEquals("one", store.getString("account:a", "key"))
    assertEquals("two", store.getString("account:b", "key"))
    assertNull(store.getString("account:a", "blob"))
    assertNull(store.getBytes("account:a", "key"))
    assertNull(store.getString("account:a", "missing"))
    assertNull(store.getBytes("account:a", "missing"))
    assertContentEquals(byteArrayOf(0, 1, 2, -1), store.getBytes("account:a", "blob"))
    assertEquals(listOf("blob", "key", "other"), store.list("account:a"))
    assertEquals(listOf("blob"), store.list("account:a", prefix = "bl"))
    assertEquals(emptyList(), store.list("account:a", prefix = "missing"))
    assertEquals(emptyList(), store.list("unknown"))

    val input = byteArrayOf(5, 6)
    store.putBytes("account:a", "owned", input)
    input[0] = 9
    val returned = store.getBytes("account:a", "owned")!!
    returned[1] = 9
    assertContentEquals(byteArrayOf(5, 6), store.getBytes("account:a", "owned"))

    store.putBytes("account:a", "key", byteArrayOf(8, 9))
    assertNull(store.getString("account:a", "key"))
    assertContentEquals(byteArrayOf(8, 9), store.getBytes("account:a", "key"))
    assertEquals(listOf("blob", "key", "other", "owned"), store.list("account:a"))
    store.putString("account:a", "key", "replaced")
    assertNull(store.getBytes("account:a", "key"))
    assertEquals("replaced", store.getString("account:a", "key"))

    assertTrue(store.delete("account:a", "blob"))
    assertFalse(store.delete("account:a", "blob"))
    assertNull(store.getBytes("account:a", "blob"))
    assertTrue(store.delete("account:a", "key"))
    assertNull(store.getString("account:a", "key"))
    assertEquals("other-value", store.getString("account:a", "other"))

    assertFailsWith<IllegalArgumentException> { store.getString(" ", "key") }
    assertFailsWith<IllegalArgumentException> { store.getString("account:a", " ") }
    assertFailsWith<IllegalArgumentException> { store.putString("account:a", "", "value") }
    assertFailsWith<IllegalArgumentException> { store.putBytes("", "key", byteArrayOf(1)) }
    assertFailsWith<IllegalArgumentException> { store.list(" ") }
    assertFailsWith<IllegalArgumentException> { store.delete("account:a", " ") }

    store.putBytes("batch:ns", "b-blob", byteArrayOf(1, 2))
    store.putStrings("batch:ns", linkedMapOf("b-2" to "two", "b-1" to "one", "a-1" to "alpha", "b-blob" to "text-now"))
    assertNull(store.getBytes("batch:ns", "b-blob"))
    assertEquals(
        linkedMapOf("b-2" to "two", "b-1" to "one"),
        store.getStrings("batch:ns", listOf("b-2", "missing", "b-1", "b-2")),
    )
    assertEquals(
        listOf("a-1", "b-1", "b-2", "b-blob"),
        store.getAllStrings("batch:ns").keys.toList(),
    )
    assertEquals(
        linkedMapOf("b-1" to "one", "b-2" to "two", "b-blob" to "text-now"),
        store.getAllStrings("batch:ns", prefix = "b-"),
    )
    assertEquals(store.getAllStrings("batch:ns"), store.readTextNamespace("batch:ns"))
    store.putBytes("batch:ns", "b-raw", byteArrayOf(9))
    assertFailsWith<IllegalStateException> { store.readTextNamespace("batch:ns") }
    assertEquals(
        linkedMapOf("b-1" to "one", "b-2" to "two", "b-blob" to "text-now"),
        store.getAllStrings("batch:ns", prefix = "b-"),
    )
    assertEquals(2, store.deleteAll("batch:ns", listOf("b-1", "b-1", "missing", "b-raw")))
    assertNull(store.getBytes("batch:ns", "b-raw"))
    assertEquals(2, store.deleteNamespace("batch:ns", prefix = "b-"))
    assertEquals(linkedMapOf("a-1" to "alpha"), store.getAllStrings("batch:ns"))
    assertEquals(1, store.deleteNamespace("batch:ns"))
    assertEquals(emptyMap(), store.getAllStrings("batch:ns"))
    assertFailsWith<IllegalArgumentException> { store.getStrings(" ", listOf("k")) }
    assertFailsWith<IllegalArgumentException> { store.getStrings("batch:ns", listOf(" ")) }
    assertFailsWith<IllegalArgumentException> { store.putStrings("batch:ns", mapOf(" " to "v")) }
    assertFailsWith<IllegalArgumentException> { store.deleteAll("batch:ns", listOf(" ")) }
    assertFailsWith<IllegalArgumentException> { store.deleteNamespace(" ") }
}
