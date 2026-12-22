package io.kotandem.app.backend.repository

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.server.transport.IdempotencyRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/**
 * Project Name: KoTandem
 * Class Name: MemoryIdempotencyTest
 * Description: 验证内存幂等存储的作用域、冲突、过期、失败重试和并发复用。
 */
class MemoryIdempotencyTest {
    private val request = IdempotencyRequest("v1.user.update", "10001", "retry-key")

    @Test
    fun replaysOnlyTheSameRequestWithinScopeAndLifetime() = runTest {
        val clock = TestTimeSource()
        val store = MemoryIdempotency(ttlMillis = 1000, clock = clock)
        var calls = 0
        suspend fun update(body: String) = store.execute(request, body) {
            calls++
            "{\"calls\":$calls}"
        }

        val first = update("body")
        assertFalse(first.replayed)
        assertEquals("{\"calls\":1}", first.body)
        val replay = update("body")
        assertTrue(replay.replayed)
        assertEquals(first.body, replay.body)
        assertEquals(1, calls)

        val conflict = assertFailsWith<RpcFailure> { update("different") }
        assertEquals(RpcError.CONFLICT, conflict.error)
        assertEquals(1, calls)

        val otherUser = store.execute(request.copy(principal = "10002"), "body") {
            calls++
            "other"
        }
        assertFalse(otherUser.replayed)
        assertEquals(2, calls)

        val otherTenant = store.execute(request.copy(tenant = "acme-2"), "body") {
            calls++
            "tenant"
        }
        assertFalse(otherTenant.replayed)
        assertEquals(3, calls)

        clock += 1001.milliseconds
        val expired = update("different")
        assertFalse(expired.replayed)
        assertEquals("{\"calls\":4}", expired.body)
    }

    @Test
    fun failureDoesNotCreateARecord() = runTest {
        val store = MemoryIdempotency()
        var calls = 0
        assertFailsWith<IllegalStateException> {
            store.execute(request, "body") {
                calls++
                error("private business failure")
            }
        }
        val retry = store.execute(request, "body") {
            calls++
            "ok"
        }
        assertFalse(retry.replayed)
        assertEquals(2, calls)
    }

    @Test
    fun concurrentCallsWaitForOneExecution() = runTest {
        val store = MemoryIdempotency()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val first = async {
            store.execute(request, "body") {
                calls++
                entered.complete(Unit)
                release.await()
                "stored"
            }
        }
        entered.await()
        val second = async { store.execute(request, "body") { calls++; "second" } }
        yield()
        assertFalse(second.isCompleted)
        release.complete(Unit)
        assertFalse(first.await().replayed)
        assertTrue(second.await().replayed)
        assertEquals("stored", second.await().body)
        assertEquals(1, calls)
    }
}
