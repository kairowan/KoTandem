package io.kotandem.cache.policy

import io.kotandem.core.context.TenantId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: TenantScopedCacheTest
 * Description: 验证租户缓存键的无歧义命名空间、批量映射、失效隔离与单飞隔离。
 */
class TenantScopedCacheTest {
    private fun cache(clock: TestTimeSource, store: MemoryCacheStore): Cache<String> =
        Cache(CachePolicy(60, localEntries = 16, jitter = TtlJitter.none), StringCodec, store, clock)

    @Test
    fun tenantScopedCachesIsolateEntriesAndInvalidation() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val shared = cache(clock, store)
        val acme = shared.tenantScoped(TenantId.parse("acme"))
        val globex = shared.tenantScoped(TenantId.parse("globex"))
        acme.put("user:1", "acme-value")
        globex.put("user:1", "globex-value")
        assertEquals("acme-value", acme.get("user:1"))
        assertEquals("globex-value", globex.get("user:1"))
        assertEquals(
            setOf(
                tenantKey(acme.tenantId, "user:1"),
                tenantKey(globex.tenantId, "user:1"),
            ),
            store.values.keys,
        )
        assertTrue(store.values.keys.all { it.startsWith("tenant:") })

        acme.invalidate("user:1")
        assertNull(acme.get("user:1"))
        assertEquals("globex-value", globex.get("user:1"))

        acme.put("user:1", "acme-new")
        acme.invalidateAll(listOf("user:1"))
        assertNull(acme.get("user:1"))
        assertEquals("globex-value", globex.get("user:1"))
    }

    @Test
    fun tenantKeysAreUnambiguousAndBoundLength() {
        val a = TenantId.parse("a")
        val ab = TenantId.parse("ab")
        val first = tenantKey(a, "b:c")
        val second = tenantKey(ab, ":c")
        assertFalse(first == second)
        assertEquals("tenant:1:a:b:c", first)
        assertEquals("tenant:2:ab::c", second)
        assertFalse(tenantKey(a, "bc") == tenantKey(ab, "c"))
        assertFalse(tenantKey(a, "x") == tenantKey(ab, "x"))
        assertEquals("tenant:64:${"A".repeat(64)}:", tenantKey(TenantId.parse("A".repeat(64)), ""))
    }

    @Test
    fun batchOperationsTranslateKeysAndPreserveNullEntries() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val shared = cache(clock, store)
        val acme = shared.tenantScoped(TenantId.parse("acme"))
        val globex = shared.tenantScoped(TenantId.parse("globex"))
        acme.putAll(mapOf("a" to "1", "b" to null))
        globex.put("a", "other")
        val values = acme.getAll(listOf("a", "b", "missing"))
        assertEquals(setOf("a", "b"), values.keys)
        assertEquals("1", values["a"])
        assertTrue(values.containsKey("b"))
        assertNull(values["b"])
        assertFalse(values.containsKey("missing"))

        acme.invalidateAll(listOf("a", "b"))
        assertNull(acme.get("a"))
        assertNull(acme.get("b"))
        assertEquals("other", globex.get("a"))
    }

    @Test
    fun singleFlightIsIsolatedPerTenant() = runTest {
        val clock = TestTimeSource()
        val store = MemoryCacheStore(clock)
        val shared = cache(clock, store)
        val acme = shared.tenantScoped(TenantId.parse("acme"))
        val globex = shared.tenantScoped(TenantId.parse("globex"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val acmeResult = async {
            acme.getOrLoad("profile") {
                started.complete(Unit)
                release.await()
                "acme"
            }
        }
        started.await()
        assertEquals("globex", globex.getOrLoad("profile") { "globex" })
        release.complete(Unit)
        assertEquals("acme", acmeResult.await())
        assertEquals("acme", acme.get("profile"))
        assertEquals("globex", globex.get("profile"))
        assertEquals(2, store.values.size)
    }
}
