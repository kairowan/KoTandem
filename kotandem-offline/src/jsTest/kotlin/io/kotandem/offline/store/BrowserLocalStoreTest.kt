package io.kotandem.offline.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Project Name: KoTandem
 * Class Name: BrowserLocalStoreTest
 * Description: 用真实浏览器验证文档并发、数据损坏、取消及失败回滚。
 */
class BrowserLocalStoreTest {
    @Test
    fun concurrentInstancesSerializeAndFailuresPreserveCommittedDocument() = runTest {
        val name = "store-test-${Random.nextLong()}"
        val document = "io.kotandem.offline.$name"
        val storage = js("window.localStorage")
        val store = BrowserLocalStore(name)
        try {
            List(12) { index ->
                async { BrowserLocalStore(name).putString("queue", "$index", "value-$index") }
            }.awaitAll()
            assertEquals(12, store.readTextNamespace("queue").size)
            store.putBytes("cache", "a", byteArrayOf(1, -2))
            assertFailsWith<IllegalStateException> { store.readTextNamespace("cache") }
            assertFailsWith<IllegalStateException> {
                store.transaction {
                    store.putString("cache", "a", "replaced")
                    store.putString("cursor", "a", "9")
                    error("abort")
                }
            }
            val ready = CompletableDeferred<Unit>()
            val writer = launch {
                store.transaction {
                    store.deleteNamespace("queue")
                    ready.complete(Unit)
                    awaitCancellation()
                }
            }
            ready.await()
            writer.cancelAndJoin()
            assertEquals(12, store.list("queue").size)
            assertContentEquals(byteArrayOf(1, -2), store.getBytes("cache", "a"))
            assertNull(store.getString("cursor", "a"))
            storage.setItem(document, "{")
            assertFails { store.putString("cache", "a", "new") }
            assertEquals("{", storage.getItem(document) as String?)
        } finally {
            storage.removeItem(document)
        }
    }
}
