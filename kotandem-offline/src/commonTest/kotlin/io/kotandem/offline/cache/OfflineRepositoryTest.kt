package io.kotandem.offline.cache

import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.offline.store.LocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OfflineRepositoryTest
 * Description: 覆盖五种读取策略、缓存回退、错误传播、编码、TTL、版本、账户与键隔离及并发一致性。
 */
class OfflineRepositoryTest {
    @Test
    fun networkOnlyPropagatesFailuresAndWritesThrough() = runTest {
        val store = InMemoryLocalStore()
        val repository = stringRepository(store)
        repository.writeThrough("acc", "key", "stale")
        var calls = 0

        val values = repository.observe("acc", "key", FetchPolicy.NETWORK_ONLY) {
            calls++
            "fresh"
        }.toList()
        assertEquals(listOf("fresh"), values)
        assertEquals(1, calls)
        assertEquals("fresh", repository.cached("acc", "key")?.value)

        val failure = IllegalStateException("network")
        val thrown = assertFailsWith<IllegalStateException> {
            repository.observe("acc", "key", FetchPolicy.NETWORK_ONLY) { throw failure }.toList()
        }
        assertSame(failure, thrown)
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.read("acc", "key", FetchPolicy.NETWORK_ONLY) { throw failure }
            },
        )
        assertEquals("fresh", repository.cached("acc", "key")?.value)
        assertEquals("read-value", repository.read("acc", "key", FetchPolicy.NETWORK_ONLY) { "read-value" })
        assertEquals("read-value", repository.cached("acc", "key")?.value)
    }

    @Test
    fun cacheOnlyReadsValidCacheAndNeverFetches() = runTest {
        val store = InMemoryLocalStore()
        var now = 1_000L
        val repository = stringRepository(store, clock = { now })
        var calls = 0
        val fetch: suspend () -> String? = {
            calls++
            error("must not fetch")
        }

        assertFailsWith<OfflineCacheMissException> {
            repository.observe("acc", "key", FetchPolicy.CACHE_ONLY, fetch).toList()
        }
        assertFailsWith<OfflineCacheMissException> {
            repository.read("acc", "key", FetchPolicy.CACHE_ONLY, fetch)
        }
        assertEquals(0, calls)

        repository.writeThrough("acc", "key", "cached", version = 2, ttlMillis = 100)
        assertEquals(listOf("cached"), repository.observe("acc", "key", FetchPolicy.CACHE_ONLY, fetch).toList())
        assertEquals("cached", repository.read("acc", "key", FetchPolicy.CACHE_ONLY, fetch))
        assertEquals(0, calls)

        now = 1_099L
        assertEquals("cached", repository.read("acc", "key", FetchPolicy.CACHE_ONLY, fetch))
        now = 1_100L
        assertFailsWith<OfflineCacheMissException> {
            repository.read("acc", "key", FetchPolicy.CACHE_ONLY, fetch)
        }
        assertNull(repository.cached("acc", "key"))
        assertTrue(store.list(cacheNamespace("acc")).isEmpty())
        assertEquals(0, calls)
    }

    @Test
    fun cacheFirstUsesCacheThenFallsBackToNetworkAndHandlesNull() = runTest {
        val store = InMemoryLocalStore()
        val repository = stringRepository(store)
        var calls = 0
        repository.writeThrough("acc", "key", "cached")

        assertEquals(
            listOf("cached"),
            repository.observe("acc", "key", FetchPolicy.CACHE_FIRST) {
                calls++
                "network"
            }.toList(),
        )
        assertEquals("cached", repository.read("acc", "key", FetchPolicy.CACHE_FIRST) {
            calls++
            "network"
        })
        assertEquals(0, calls)

        assertTrue(repository.invalidate("acc", "key"))
        assertEquals(
            listOf("network"),
            repository.observe("acc", "key", FetchPolicy.CACHE_FIRST) {
                calls++
                "network"
            }.toList(),
        )
        assertEquals(1, calls)
        assertEquals("network", repository.cached("acc", "key")?.value)

        repository.invalidate("acc", "key")
        val failure = IllegalStateException("down")
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.observe("acc", "key", FetchPolicy.CACHE_FIRST) { throw failure }.toList()
            },
        )
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.read("acc", "key", FetchPolicy.CACHE_FIRST) { throw failure }
            },
        )
        assertEquals(emptyList(), repository.observe("acc", "key", FetchPolicy.CACHE_FIRST) { null }.toList())
        assertNull(repository.read("acc", "key", FetchPolicy.CACHE_FIRST) { null })
        assertNull(repository.cached("acc", "key"))
    }

    @Test
    fun networkFirstPrefersNetworkAndFallsBackOnlyOnFailure() = runTest {
        val store = InMemoryLocalStore()
        val repository = stringRepository(store)
        val failure = IllegalStateException("offline")
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.observe("acc", "key", FetchPolicy.NETWORK_FIRST) { throw failure }.toList()
            },
        )
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.read("acc", "key", FetchPolicy.NETWORK_FIRST) { throw failure }
            },
        )

        repository.writeThrough("acc", "key", "cached")
        assertEquals(
            listOf("cached"),
            repository.observe("acc", "key", FetchPolicy.NETWORK_FIRST) { throw failure }.toList(),
        )
        assertEquals("cached", repository.read("acc", "key", FetchPolicy.NETWORK_FIRST) { throw failure })

        assertEquals(listOf("fresh"), repository.observe("acc", "key", FetchPolicy.NETWORK_FIRST) { "fresh" }.toList())
        assertEquals("fresh", repository.cached("acc", "key")?.value)
        assertNull(repository.observe("acc", "key", FetchPolicy.NETWORK_FIRST) { null }.toList().singleOrNull())
        assertNull(repository.cached("acc", "key"))
        assertNull(repository.read("acc", "key", FetchPolicy.NETWORK_FIRST) { null })
    }

    @Test
    fun cacheAndNetworkEmitsBothDeduplicatesAndFallsBackAfterCacheEmission() = runTest {
        val store = InMemoryLocalStore()
        val repository = stringRepository(store)
        repository.writeThrough("acc", "key", "same")
        assertEquals(
            listOf("same"),
            repository.observe("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { "same" }.toList(),
        )

        repository.writeThrough("acc", "key", "old")
        assertEquals(
            listOf("old", "new"),
            repository.observe("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { "new" }.toList(),
        )
        assertEquals("new", repository.cached("acc", "key")?.value)

        repository.writeThrough("acc", "key", "cached")
        val failure = IllegalStateException("offline")
        assertEquals(
            listOf("cached"),
            repository.observe("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { throw failure }.toList(),
        )
        assertEquals("cached", repository.cached("acc", "key")?.value)
        assertEquals("cached", repository.read("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { throw failure })

        repository.writeThrough("acc", "key", "stale")
        assertEquals(
            listOf("stale"),
            repository.observe("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { null }.toList(),
        )
        assertNull(repository.cached("acc", "key"))
        repository.writeThrough("acc", "key", "stale-again")
        assertNull(repository.read("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { null })
        assertNull(repository.cached("acc", "key"))

        assertFalse(repository.invalidate("acc", "key"))
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.observe("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { throw failure }.toList()
            },
        )
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                repository.read("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { throw failure }
            },
        )
        assertEquals(
            listOf("first"),
            repository.observe("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { "first" }.toList(),
        )
        assertEquals("network", repository.read("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { "network" })
        assertEquals("network", repository.cached("acc", "key")?.value)
    }

    @Test
    fun cacheEntriesCarryWriteTimeVersionAndOptionalTtl() = runTest {
        val store = InMemoryLocalStore()
        var now = 1_000L
        val repository = stringRepository(store, clock = { now }, defaultTtlMillis = 50)
        val written = repository.writeThrough("acc", "key", "value", version = 7, ttlMillis = 10)
        assertEquals(1_000L, written.writtenAt)
        assertEquals(7L, written.version)
        assertEquals(10L, written.ttlMillis)
        assertEquals(written, repository.cached("acc", "key"))
        assertFalse(written.isExpired(1_009L))
        assertTrue(written.isExpired(1_010L))

        now = 1_009L
        assertEquals("value", repository.read("acc", "key", FetchPolicy.CACHE_ONLY) { error("must not fetch") })
        now = 1_010L
        assertNull(repository.cached("acc", "key"))
        assertFailsWith<OfflineCacheMissException> {
            repository.read("acc", "key", FetchPolicy.CACHE_ONLY) { error("must not fetch") }
        }

        now = 2_000L
        assertEquals(
            listOf("auto"),
            repository.observe("acc", "auto", FetchPolicy.CACHE_FIRST) { "auto" }.toList(),
        )
        val automatic = repository.cached("acc", "auto")
        assertNotNull(automatic)
        assertEquals(2_000L, automatic.writtenAt)
        assertEquals(0L, automatic.version)
        assertEquals(50L, automatic.ttlMillis)
        now = 2_050L
        assertNull(repository.cached("acc", "auto"))

        now = 3_000L
        repository.writeThrough("acc", "permanent", "value", ttlMillis = null)
        now = 1_000_000L
        assertEquals("value", repository.cached("acc", "permanent")?.value)

        assertFailsWith<IllegalArgumentException> { repository.writeThrough("acc", "bad", "v", ttlMillis = 0) }
        assertFailsWith<IllegalArgumentException> { repository.writeThrough("acc", "bad", "v", version = -1) }
        assertFailsWith<IllegalArgumentException> {
            OfflineRepository(store, StringOfflineCodec, defaultTtlMillis = 0)
        }
    }

    @Test
    fun encodingFailureAfterNetworkSuccessPropagatesWithoutBeingTreatedAsNetworkFallback() = runTest {
        val store = InMemoryLocalStore()
        val codec = object : OfflineCodec<String> {
            override fun encode(value: String): String {
                if (value == "bad") throw IllegalStateException("encode failed")
                return value
            }

            override fun decode(encoded: String): String = encoded
        }
        val repository = OfflineRepository(store, codec, clock = { 1_000L })
        repository.writeThrough("acc", "key", "cached")
        assertFailsWith<IllegalStateException> {
            repository.read("acc", "key", FetchPolicy.NETWORK_FIRST) { "bad" }
        }
        assertEquals("cached", repository.cached("acc", "key")?.value)
        assertFailsWith<IllegalStateException> {
            repository.read("acc", "key", FetchPolicy.CACHE_AND_NETWORK) { "bad" }
        }
        assertEquals("cached", repository.cached("acc", "key")?.value)
    }

    @Test
    fun stringAndJsonHelpersRoundTripEscapedValuesAndCorruptCacheIsMiss() = runTest {
        val store = InMemoryLocalStore()
        val codec = JsonOfflineCodec<Map<String, String>>(
            encodeValue = { values -> buildJsonObject { for ((name, value) in values) put(name, value) } },
            decodeValue = { element: JsonElement ->
                element.jsonObject.entries.associate { (name, value) -> name to value.jsonPrimitive.content }
            },
        )
        val repository = OfflineRepository(store, codec, clock = { 500L })
        val value = mapOf("name" to "Ada", "quoted" to "a\"b\\c\n")
        repository.writeThrough("acc", "profile", value, version = 2, ttlMillis = 100)
        assertEquals(value, repository.cached("acc", "profile")?.value)
        assertEquals(value, codec.decode(codec.encode(value)))
        assertEquals("a\"b\\c\n", StringOfflineCodec.decode(StringOfflineCodec.encode("a\"b\\c\n")))

        val raw = "a\"b\\c\n"
        store.putString(cacheNamespace("acc"), "corrupt-json", "{not json")
        assertNull(repository.cached("acc", "corrupt-json"))
        assertNull(store.getString(cacheNamespace("acc"), "corrupt-json"))
        store.putString(
            cacheNamespace("acc"),
            "corrupt-payload",
            "{\"format\":1,\"writtenAt\":1,\"version\":0,\"payload\":\"[]\"}",
        )
        assertNull(repository.cached("acc", "corrupt-payload"))
        assertNull(store.getString(cacheNamespace("acc"), "corrupt-payload"))
        store.putString(cacheNamespace("acc"), "bad-format", "{\"format\":2,\"payload\":\"[]\"}")
        assertNull(repository.cached("acc", "bad-format"))
        assertEquals(raw, StringOfflineCodec.encode(raw))
    }

    @Test
    fun rejectsBlankIdentifiersAndIsolatesAccountsKeysAndPolicies() = runTest {
        val store = InMemoryLocalStore()
        val repository = stringRepository(store)
        var calls = 0
        assertFailsWith<IllegalArgumentException> {
            repository.read(" ", "key", FetchPolicy.CACHE_FIRST) {
                calls++
                "value"
            }
        }
        assertFailsWith<IllegalArgumentException> {
            repository.read("acc", "", FetchPolicy.CACHE_FIRST) {
                calls++
                "value"
            }
        }
        assertFailsWith<IllegalArgumentException> {
            repository.observe("acc", " ", FetchPolicy.NETWORK_ONLY) {
                calls++
                "value"
            }.toList()
        }
        assertFailsWith<IllegalArgumentException> { repository.writeThrough("", "key", "value") }
        assertFailsWith<IllegalArgumentException> { repository.cached("acc", "") }
        assertFailsWith<IllegalArgumentException> { repository.invalidate(" ", "key") }
        assertFailsWith<IllegalArgumentException> { repository.optimisticUpdate("acc", " ") { it } }
        assertEquals(0, calls)

        repository.writeThrough("a:b", "c", "first", version = 1)
        repository.writeThrough("a", "b:c", "second", version = 2)
        assertEquals("first", repository.read("a:b", "c", FetchPolicy.CACHE_ONLY) { error("must not fetch") })
        assertEquals("second", repository.read("a", "b:c", FetchPolicy.CACHE_ONLY) { error("must not fetch") })

        val otherStore = InMemoryLocalStore()
        val networkRepository = stringRepository(otherStore)
        assertEquals(
            listOf("from-network"),
            networkRepository.observe("acct", "shared", FetchPolicy.NETWORK_ONLY) { "from-network" }.toList(),
        )
        assertEquals(
            "from-network",
            networkRepository.read("acct", "shared", FetchPolicy.CACHE_ONLY) { error("must not fetch") },
        )
    }

    @Test
    fun concurrentCacheWritersKeepEachRecordDecodableAndConsistent() = runTest {
        val store = InMemoryLocalStore()
        val repository = OfflineRepository(store, StringOfflineCodec, clock = { 1_000L })
        coroutineScope {
            List(80) { index ->
                async(Dispatchers.Default) {
                    val key = "key-${index % 8}"
                    repository.writeThrough("acc", key, "value-$index", version = index.toLong())
                    val snapshot = repository.cached("acc", key)
                    assertNotNull(snapshot)
                    assertEquals(snapshot.value.removePrefix("value-").toInt().toLong(), snapshot.version)
                }
            }.awaitAll()
        }
        assertEquals(8, store.list(cacheNamespace("acc")).size)
        for (index in 0 until 8) {
            val entry = repository.cached("acc", "key-$index")
            assertNotNull(entry)
            assertEquals(entry.value.removePrefix("value-").toInt().toLong(), entry.version)
        }
    }
}

private fun stringRepository(
    store: LocalStore,
    clock: () -> Long = { 1_000L },
    defaultTtlMillis: Long? = null,
): OfflineRepository<String> =
    OfflineRepository(store, StringOfflineCodec, clock, defaultTtlMillis)
