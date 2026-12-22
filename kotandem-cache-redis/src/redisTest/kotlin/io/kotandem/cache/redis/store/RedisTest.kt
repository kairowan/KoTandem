package io.kotandem.cache.redis.store

import io.kotandem.cache.policy.WindowPolicy
import io.kotandem.cache.store.CacheUnavailable
import io.kotandem.cache.store.CacheWrite
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: RedisTest
 * Description: 在私有 Redis 实例中验证二进制帧、过期、命名空间和多连接并发扣减。
 */
@OptIn(ExperimentalForeignApi::class)
class RedisTest {
    private val path = checkNotNull(getenv("KOTANDEM_TEST_REDIS")?.toKString())

    @Test
    fun roundTripAndExpiry(): Unit = runBlocking {
        Redis(path, "first").use { cache ->
            val bytes = "张三\r\n\u0000".encodeToByteArray() + byteArrayOf(-1, 0)
            assertNull(cache.get("row"))
            cache.put("row", bytes, 20)
            assertContentEquals(bytes, cache.get("row"))
            Redis(path, "second").use { assertNull(it.get("row")) }
            assertTrue(cache.remove("row"))
            assertFalse(cache.remove("row"))
            cache.put("row", byteArrayOf(), 1)
            assertContentEquals(byteArrayOf(), cache.get("row"))
            delay(1100)
            assertNull(cache.get("row"))
        }
    }

    @Test
    fun sharedCounterIsAtomic(): Unit = runBlocking {
        Redis(path, "limits").use { a ->
            Redis(path, "limits").use { b ->
                val policy = WindowPolicy(2, 5, 3)
                val results = List(12) { i -> async { (if (i % 2 == 0) a else b).acquire("one", policy) } }
                assertEquals(3, results.awaitAll().count { it })
                assertTrue(a.acquire("two", policy))
                assertTrue(b.acquire("two", policy))
                assertFalse(a.acquire("three", policy))
                delay(2100)
                assertTrue(b.acquire("one", policy))
            }
        }
    }

    @Test
    fun concurrentResponsesStayPairedAndCloseStopsBorrowing(): Unit = runBlocking {
        val cache = Redis(path, "reuse")
        cache.use {
            List(24) { i ->
                async {
                    val value = ByteArray(256 + i) { i.toByte() }
                    cache.put("row$i", value, 30)
                    assertContentEquals(value, cache.get("row$i"))
                }
            }.awaitAll()
        }
        assertFailsWith<CacheUnavailable> { cache.get("row0") }
    }

    @Test
    fun missingSocketFailsWithoutConfiguration(): Unit = runBlocking {
        Redis("$path.missing", "missing").use {
            val error = assertFailsWith<CacheUnavailable> { it.get("private") }
            assertFalse(path in error.toString() || "private" in error.toString())
        }
    }

    @Test
    fun batchOperationsRoundTripAndRemove(): Unit = runBlocking {
        Redis(path, "batch").use { cache ->
            assertTrue(cache.getAll(emptyList()).isEmpty())
            cache.applyAll(emptyList())
            cache.applyAll(
                listOf(
                    CacheWrite.Put("one", "1".encodeToByteArray(), 20),
                    CacheWrite.Put("two", "2".encodeToByteArray(), 20),
                ),
            )
            val values = cache.getAll(listOf("one", "two", "missing"))
            assertEquals(setOf("one", "two"), values.keys)
            assertContentEquals("1".encodeToByteArray(), values.getValue("one"))
            assertContentEquals("2".encodeToByteArray(), values.getValue("two"))
            cache.applyAll(
                listOf(
                    CacheWrite.Remove("one"),
                    CacheWrite.Put("three", byteArrayOf(), 20),
                ),
            )
            assertNull(cache.get("one"))
            assertContentEquals(byteArrayOf(), cache.get("three"))
            assertTrue(cache.remove("two"))
        }
    }

    @Test
    fun invalidationChannelBroadcastsKeysToOtherInstance(): Unit = runBlocking {
        RedisInvalidationChannel(path, "invalidation").use { publisher ->
            RedisInvalidationChannel(path, "invalidation").use { subscriber ->
                val received = CompletableDeferred<List<String>>()
                val subscription = subscriber.subscribe { keys -> received.complete(keys) }
                try {
                    withTimeout(5_000) {
                        while (!received.isCompleted) {
                            publisher.publish(listOf("key-a", "key-b"))
                            delay(50)
                        }
                    }
                    assertEquals(listOf("key-a", "key-b"), received.await())
                } finally {
                    subscription.close()
                }
            }
        }
    }
}
